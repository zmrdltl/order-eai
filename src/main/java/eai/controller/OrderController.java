package eai.controller;

import com.google.gson.Gson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import eai.dto.ApiResponse;
import eai.dto.OrderResult;
import eai.dto.ParsedOrders;
import eai.model.Order;
import eai.model.Receipt;
import eai.parser.InvalidOrderXml;
import eai.parser.OrderXmlParser;
import eai.repository.Database;
import eai.service.export.ExportService;
import eai.service.export.ReportCsv;
import eai.service.order.OrderService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.xml.parsers.ParserConfigurationException;

public final class OrderController implements AutoCloseable {
    public static final int DRAIN_SECONDS = 20;
    private static final Gson JSON = new Gson();
    private static final Pattern ORDER_PATH = Pattern.compile("/orders/(" + Order.ID.pattern() + ")");
    private static final Pattern XML_TYPE = Pattern.compile(
            "(?i)(?:application|text)/xml(?:\\s*;\\s*charset\\s*=\\s*(?:\"(utf-8|euc-kr)\"|(utf-8|euc-kr)))?");

    private final HttpServer server;
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(
            8, 8, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.CallerRunsPolicy());
    private final Semaphore reports = new Semaphore(2);
    private final AtomicInteger active = new AtomicInteger();
    private volatile boolean stopping;
    private final ExportService exports;
    private final OrderService orderService;
    private final Consumer<String> audit;
    private final OrderXmlParser xml = new OrderXmlParser();

    public OrderController(int port, OrderService orderService, ExportService exports, Consumer<String> audit)
            throws IOException, ParserConfigurationException {
        this.exports = exports;
        this.audit = audit;
        this.orderService = orderService;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 64);
        server.setExecutor(pool);
        server.createContext("/", this::handle);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private record Reply(
            int code, String status, String receipt, OrderResult orderResult, String detail, String reportAction) {
        Reply(int code, String status, String receipt, OrderResult result) {
            this(code, status, receipt, result, null, null);
        }

        Reply(int code, String status, String receipt) {
            this(code, status, receipt, null);
        }

        Reply(int code, String status) {
            this(code, status, "");
        }
    }

    private void handle(HttpExchange exchange) {
        active.incrementAndGet();
        try (exchange) {
            if (stopping) {
                return;
            }
            String trace = UUID.randomUUID().toString();
            Reply reply = dispatch(exchange, trace);
            boolean export = "/exports".equals(exchange.getRequestURI().getRawPath());
            String message = reply.detail != null
                    ? reply.detail
                    : ResponseMessages.describe(reply.status, reply.code, reply.orderResult, export);
            audit.accept("api " + trace + " " + reply.code + " " + reply.status + " " + reply.receipt + " " + message);
            var response = new ApiResponse(reply.status, message, reply.receipt, reply.orderResult, reply.reportAction);
            byte[] json = (JSON.toJson(response) + "\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Trace-Id", trace);
            try {
                exchange.sendResponseHeaders(reply.code, json.length);
                exchange.getResponseBody().write(json);
            } catch (IOException lost) {
                audit.accept("api " + trace + " RESPONSE_LOST 응답을 전달하지 못했습니다. 같은 요청 키로 결과를 확인하세요.");
            }
        } finally {
            active.decrementAndGet();
        }
    }

    private Reply dispatch(HttpExchange exchange, String trace) {
        try {
            return route(exchange, trace);
        } catch (OrderService.JournalUnavailable unavailable) {
            audit.accept("api " + trace + " " + OrderService.UNAVAILABLE + " "
                    + unavailable.getCause().getClass().getSimpleName());
            return new Reply(503, OrderService.UNAVAILABLE, "", unavailable.partial());
        } catch (SQLException unavailable) {
            audit.accept("api " + trace + " DB_ERROR " + Database.errorCode(unavailable));
            return new Reply(503, "DB_UNAVAILABLE");
        } catch (IOException readFailure) {
            return new Reply(400, "INCOMPLETE");
        } catch (RuntimeException problem) {
            audit.accept(
                    "api " + trace + " INTERNAL_ERROR " + problem.getClass().getSimpleName());
            return new Reply(500, "ERROR");
        }
    }

    private Reply route(HttpExchange x, String trace)
            throws IOException, SQLException, OrderService.JournalUnavailable {
        String path = x.getRequestURI().getRawPath();
        String method = x.getRequestMethod();
        if (x.getRequestURI().getRawQuery() != null || x.getRequestHeaders().containsKey("Origin")) {
            return new Reply(400, "LOCAL_API_ONLY");
        }
        var orderPath = ORDER_PATH.matcher(path);
        if (orderPath.matches()) {
            return method.equals("GET") ? orderStatus(orderPath.group(1)) : wrongMethod(x, "GET");
        }
        return switch (path) {
            case "/orders" -> method.equals("POST") ? acceptOrder(x, trace) : wrongMethod(x, "POST");
            case "/exports" -> method.equals("POST") ? requestExport(x) : wrongMethod(x, "POST");
            default -> new Reply(404, "ROUTE_NOT_FOUND");
        };
    }

    private Reply orderStatus(String id) throws SQLException {
        var result = orderService.findStatus(id);
        if (result == null) {
            return new Reply(404, "ORDER_NOT_FOUND");
        }
        return new Reply(200, result.status(), result.receipt());
    }

    private Reply acceptOrder(HttpExchange x, String trace) throws IOException, OrderService.JournalUnavailable {
        var types = x.getRequestHeaders().get("Content-Type");
        if (types == null || types.size() != 1) {
            return new Reply(415, "EXPECTED_XML");
        }
        var format = XML_TYPE.matcher(types.get(0).trim());
        if (!format.matches()) {
            return new Reply(415, "EXPECTED_XML");
        }
        String encoding = format.group(1) == null ? format.group(2) : format.group(1);
        byte[] payload = x.getRequestBody().readNBytes(OrderXmlParser.LIMIT + 1);
        if (payload.length > OrderXmlParser.LIMIT) {
            return new Reply(413, "TOO_LARGE");
        }
        String key = requestKey(x);
        if (key == null) {
            return new Reply(400, "INVALID_IDEMPOTENCY_KEY");
        }
        ParsedOrders parsed;
        try {
            parsed = xml.parse(payload, encoding);
        } catch (InvalidOrderXml invalid) {
            return new Reply(400, "INVALID", "", null, invalid.getMessage(), null);
        } catch (IllegalArgumentException invalid) {
            return new Reply(400, "INVALID");
        }
        try {
            return orderReply(orderService.accept(parsed, key, trace));
        } catch (OrderService.RequestConflict conflict) {
            return new Reply(409, "CONFLICT");
        }
    }

    private static String requestKey(HttpExchange x) {
        var keys = x.getRequestHeaders().get("Idempotency-Key");
        if (keys != null && (keys.size() != 1 || !Receipt.validKey(keys.get(0)))) {
            return null;
        }
        String key = keys == null ? UUID.randomUUID().toString() : keys.get(0);
        x.getResponseHeaders().set("Idempotency-Key", key);
        return key;
    }

    private Reply requestExport(HttpExchange x) throws IOException {
        String key = requestKey(x);
        if (key == null || x.getRequestBody().read() != -1) {
            return new Reply(400, "INVALID");
        }
        if (!reports.tryAcquire()) {
            x.getResponseHeaders().set("Retry-After", "2");
            return new Reply(503, "EXPORT_BUSY", exports.receipt(key));
        }
        try {
            return export(key);
        } finally {
            reports.release();
        }
    }

    private static Reply orderReply(OrderResult orderResult) {
        if (orderResult.failure() != null) {
            int code = orderResult.failure().equals("FIELD_TOO_LONG") ? 422 : 503;
            return new Reply(code, "INCOMPLETE", "", orderResult);
        }
        int code = orderResult.rows().isEmpty() ? 422 : 200;
        for (var row : orderResult.rows()) {
            code = Math.max(
                    code,
                    switch (row.status()) {
                        case CREATED -> 201;
                        case REPLAY, ROLLED_BACK -> 200;
                        case CONFLICT -> 409;
                        case FIELD_TOO_LONG -> 422;
                        case ORDER_ACCEPT_ERROR, ORDER_REPLAY_LOOKUP -> 503;
                    });
        }
        if (code < 500) {
            for (var issue : orderResult.issues()) {
                if (issue.code().equals(OrderService.MISSING_HISTORY)
                        || issue.code().equals(OrderService.EXHAUSTED)) {
                    return new Reply(409, issue.code(), "", orderResult);
                }
            }
        }
        if (code >= 400) {
            return new Reply(code, "INCOMPLETE", "", orderResult);
        }
        String status = orderResult.issues().isEmpty() ? "ACCEPTED" : "ACCEPTED_WITH_WARNINGS";
        return new Reply(code, status, "", orderResult);
    }

    private Reply export(String key) {
        ExportService.Job job;
        try {
            job = exports.request(key);
        } catch (ReportCsv.InvalidRow invalid) {
            return new Reply(422, "INVALID_REPORT_ROW", exports.receipt(key));
        } catch (SQLException failure) {
            String receipt = exports.receipt(key);
            audit.accept("export " + receipt + " QUERY_FAILED " + Database.errorCode(failure));
            return new Reply(503, "REPORT_QUERY_FAILED", receipt);
        } catch (UncheckedIOException failure) {
            String receipt = exports.receipt(key);
            audit.accept("export " + receipt + " JOURNAL_UNAVAILABLE "
                    + failure.getCause().getClass().getSimpleName());
            return new Reply(503, "JOURNAL_UNAVAILABLE", receipt);
        }
        String status = job.state().name();
        return switch (job.state()) {
            case SENT ->
                new Reply(
                        job.action() == ExportService.Action.REPLAYED ? 200 : 201,
                        status,
                        job.receipt(),
                        null,
                        ResponseMessages.sent(job.action()),
                        job.action().name());
            case SENDING -> new Reply(202, status, job.receipt());
            case UNCERTAIN -> new Reply(409, status, job.receipt());
            case READY -> new Reply(503, status, job.receipt());
            case PREPARING -> throw new IllegalStateException();
        };
    }

    private Reply wrongMethod(HttpExchange x, String allowed) {
        x.getResponseHeaders().set("Allow", allowed);
        return new Reply(405, "METHOD");
    }

    @Override
    public void close() {
        // 처리 중인 요청이 없으면 유휴 연결 때문에 종료가 늦어지지 않게 한다.
        stopping = true;
        server.stop(active.get() == 0 ? 0 : DRAIN_SECONDS);
        pool.shutdownNow();
        try {
            if (!pool.awaitTermination(2, TimeUnit.SECONDS)) {
                audit.accept("api STOP_TIMEOUT 종료 대기 시간이 지났습니다. 처리 중이던 요청의 결과를 확인하세요.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
