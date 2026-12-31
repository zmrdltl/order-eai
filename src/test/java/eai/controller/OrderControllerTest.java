package eai.controller;

import static eai.repository.TestDatabases.scalar;
import static org.junit.jupiter.api.Assertions.*;

import eai.model.Order;
import eai.model.Receipt;
import eai.parser.OrderXmlParser;
import eai.repository.OrderRepository;
import eai.repository.TestDatabases;
import eai.service.export.ExportService;
import eai.service.export.Upload;
import eai.service.order.OrderService;
import eai.service.order.OrderTestSupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class OrderControllerTest extends OrderTestSupport {
    static final HttpClient CLIENT =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    final ConcurrentLinkedQueue<String> lines = new ConcurrentLinkedQueue<>();

    @TempDir
    Path journal;

    OrderController api;
    OrderService orderService;
    String xml;

    @BeforeEach
    void open() throws Exception {
        xml = XML;
        open(new ExportService(orders, journal, (id, bytes) -> Upload.Outcome.SENT), journal.resolve("numbers"));
    }

    private void open(ExportService exports, Path directory) throws Exception {
        orderService = new OrderService(orders, directory, lines::add);
        api = new OrderController(0, orderService, exports, lines::add);
    }

    @AfterEach
    void stop() {
        if (api != null) {
            api.close();
            api = null;
        }
        if (orderService != null) {
            orderService.close();
            orderService = null;
        }
    }

    HttpResponse<String> post(String path, String body, String... headers) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            builder.headers(headers);
        }
        return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> order(String payload) throws Exception {
        return order(payload, "cart-01");
    }

    private HttpResponse<String> order(String payload, String key) throws Exception {
        return post("/orders", payload, "Content-Type", "application/xml; charset=UTF-8", "Idempotency-Key", key);
    }

    @Test
    void restartingTheListenerKeepsTheOrderRegistryOpen() throws Exception {
        assertEquals(201, order(xml).statusCode());
        api.close();
        var exports = new ExportService(orders, journal, (id, bytes) -> fail());
        api = new OrderController(0, orderService, exports, lines::add);
        assertEquals(200, order(xml).statusCode());
        assertEquals(201, order(xml.replace("SKU42", "new"), "new").statusCode());
        assertEquals(2, orders.pending(null, 10).size());
    }

    @Test
    void orderLookupExplainsTheStatusWithoutExposingTheOrder() throws Exception {
        var lookup = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + "/orders/A000"))
                .build();
        assertEquals(
                404, CLIENT.send(lookup, HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(201, order(xml).statusCode());
        var response = CLIENT.send(lookup, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var body = com.google.gson.JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals(java.util.Set.of("status", "receipt", "message"), body.keySet());
        assertEquals("PENDING", body.get("status").getAsString());
        assertTrue(body.get("message").getAsString().contains("다시 조회"));
        assertEquals(orders.find("A000").receipt(), body.get("receipt").getAsString());
    }

    @Test
    void missingOrderAndUnknownShipmentStatusHaveDifferentExplanations() throws Exception {
        var lookup = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + "/orders/A000"))
                .build();
        var missing = CLIENT.send(lookup, HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode());
        assertTrue(missing.body().contains("ORDER_NOT_FOUND"));
        assertTrue(missing.body().contains("주문번호"));
        assertTrue(post("/missing", "").body().contains("ROUTE_NOT_FOUND"));
        assertEquals(201, order(xml).statusCode());
        for (String status : List.of("NULL", "'unrecognized'")) {
            orders.db().transaction(c -> update(c, "UPDATE ORDER_TB SET STATUS=" + status));
            var existing = CLIENT.send(lookup, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, existing.statusCode());
            var json = com.google.gson.JsonParser.parseString(existing.body()).getAsJsonObject();
            assertEquals("UNKNOWN", json.get("status").getAsString());
            assertEquals(orders.find("A000").receipt(), json.get("receipt").getAsString());
            assertTrue(json.get("message").getAsString().contains("배송 상태"));
            assertFalse(existing.body().contains("unrecognized"));
        }
    }

    @Test
    void fullReplayAndConflictSemantics() throws Exception {
        var created = order(xml);
        assertEquals(201, created.statusCode());
        var replay = order(xml.replace("  ", ""));
        assertEquals(200, replay.statusCode());
        assertTrue(created.body().contains("저장을 확인했습니다"));
        assertTrue(replay.body().contains("새 주문은 추가하지 않았습니다"));
        assertEquals(
                batch(created).toString().replace("CREATED", "REPLAY"),
                batch(replay).toString());
        assertNotEquals(
                created.headers().firstValue("X-Trace-Id"), replay.headers().firstValue("X-Trace-Id"));
        assertEquals(409, order(xml.replace("테스트", "변경")).statusCode());
        assertEquals("테스트", orders.find("A000").order().name());
        assertEquals(201, post("/exports", "", "Idempotency-Key", "report-1").statusCode());
        assertEquals(200, post("/exports", "", "Idempotency-Key", "report-1").statusCode());
        String logs = String.join("\n", lines);
        for (String secret : new String[] {"테스트", "SKU42", "가상 배송지", "A000", "report-1", "<HEADER>"}) {
            assertFalse(logs.contains(secret));
        }
    }

    @Test
    void onlySupportedRoutesAdvertiseAllowedMethods() throws Exception {
        var writeToStatus = post("/orders/A000", "");
        assertEquals(405, writeToStatus.statusCode());
        assertEquals("GET", writeToStatus.headers().firstValue("Allow").orElseThrow());
        for (var path : new String[] {"/orders", "/exports"}) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            var reply = CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
            assertEquals(405, reply.statusCode());
            assertEquals("POST", reply.headers().firstValue("Allow").orElseThrow());
        }
        for (var path : new String[] {"/orders/a000", "/orders/A000/", "/orders/A0000", "/orders/%41000"}) {
            assertEquals(404, post(path, "").statusCode());
        }
        assertTrue(orders.pending(null, 1).isEmpty());
    }

    @Test
    void missingKeyCreatesANewRequestAndReturnsItsKey() throws Exception {
        var first = post("/orders", xml, "Content-Type", "application/xml");
        var second = post("/orders", xml, "Content-Type", "application/xml");
        assertEquals(201, first.statusCode());
        assertEquals(201, second.statusCode());
        var key = first.headers().firstValue("Idempotency-Key").orElseThrow();
        assertNotEquals(key, second.headers().firstValue("Idempotency-Key").orElseThrow());
        assertEquals(
                batch(first).toString().replace("CREATED", "REPLAY"),
                batch(order(xml, key)).toString());
        assertEquals(2, orders.pending(null, 3).size());
        var exported = post("/exports", "");
        assertEquals(201, exported.statusCode());
        String report = exported.headers().firstValue("Idempotency-Key").orElseThrow();
        assertEquals(200, post("/exports", "", "Idempotency-Key", report).statusCode());
    }

    @Test
    void rejectsInvalidOrMultipleKeysBeforeAcceptingAnyOrder() throws Exception {
        for (String key : new String[] {"", "a b", "a".repeat(256)}) {
            var reply = post("/orders", xml, "Content-Type", "application/xml", "Idempotency-Key", key);
            assertEquals(400, reply.statusCode());
            assertTrue(reply.body().contains("INVALID_IDEMPOTENCY_KEY"));
        }
        assertEquals(
                400,
                post(
                                "/orders",
                                xml,
                                "Content-Type",
                                "application/xml",
                                "Idempotency-Key",
                                "first",
                                "Idempotency-Key",
                                "second")
                        .statusCode());
        assertTrue(orders.pending(null, 1).isEmpty());
        assertEquals(201, order(xml).statusCode());
        assertNotNull(orders.find("A000"));
    }

    @Test
    void acceptsXmlCommentsAndCdataBeyondTheOldSizeLimit() throws Exception {
        String body = xml.replace("<orders>", "<orders><!--" + "x".repeat(17000) + "-->")
                .replace("연필", "<![CDATA[연필]]>");
        assertEquals(
                201,
                post("/orders", body, "Content-Type", "text/xml", "Idempotency-Key", "cart-01")
                        .statusCode());
        assertEquals(200, order(xml).statusCode());
        assertEquals("연필", orders.find("A000").order().itemName());
    }

    @Test
    void boundsAndRouting() throws Exception {
        assertEquals(415, post("/orders", xml).statusCode());
        assertEquals(
                415,
                post(
                                "/orders",
                                xml,
                                "Content-Type",
                                "application/xml; charset=utf-8",
                                "Content-Type",
                                "application/xml; charset=euc-kr")
                        .statusCode());
        assertEquals(413, order(" ".repeat(OrderXmlParser.LIMIT + 1)).statusCode());
        assertEquals(400, post("/exports", "body").statusCode());
        assertEquals(400, post("/exports", "body", "Idempotency-Key", "one").statusCode());
        assertEquals(404, post("/ordersXYZ", xml).statusCode());
        assertEquals(400, post("/orders", xml, "Origin", "null").statusCode());
        assertEquals(400, post("/orders?applicantKey=other", xml).statusCode());
    }

    static Stream<String> invalid() throws Exception {
        String valid = XML;
        return Stream.of(
                "<!DOCTYPE orders [<!ENTITY x SYSTEM 'file:///nonexistent'>]>" + valid.replace("테스트", "&x;"),
                "<!DOCTYPE orders>" + valid,
                valid.replace("<orders>", "<orders extra='1'>"),
                valid.replace("<NAME>", "<NAME>A</NAME><NAME>"),
                valid.replace("<NAME>", "<unknown>x</unknown><NAME>"),
                valid.replace("SKU42", "   "),
                valid.replace("demo", "u".repeat(101)),
                valid.replace("1200", "9".repeat(101)),
                valid.replace("demo", ""),
                valid.replace("가상 배송지", "a".repeat(101)),
                valid.replace("테스트", "<inner>n</inner>"),
                valid.replace("가상 배송지", ""),
                valid.replace("<USER_ID>demo</USER_ID>", ""),
                valid.replace("</orders>", "unexpected</orders>"),
                valid.replace("<ITEM>", "<ITEM a='b'>"),
                valid.replace("연필", "x".repeat(101)),
                "<?xml version='1.0' encoding='US-ASCII'?>" + valid,
                "<order/>",
                "<orders/>");
    }

    @ParameterizedTest(name = "reject invalid payload {index}")
    @MethodSource("invalid")
    void malformed(String payload) throws Exception {
        assertEquals(400, order(payload).statusCode());
        assertTrue(orders.pending(null, 1).isEmpty());
    }

    @Test
    void invalidXmlIdentifiesTheFirstBadFieldWithoutEchoingInput() throws Exception {
        String second = xml.substring(xml.indexOf("<ITEM>"), xml.indexOf("</ITEM>") + 7);
        String repeated = xml.replace("</orders>", second + "</orders>");
        invalidField(xml.replace("가상 배송지", ""), "HEADER 1번", "ADDRESS", "비어");
        invalidField(xml.replace("<PRICE>1200</PRICE>", ""), "ITEM 1번", "PRICE", "없습니다");
        invalidField(xml.replace("</ITEM>", "<PRICE>비공개</PRICE></ITEM>"), "ITEM 1번", "PRICE", "중복");
        invalidField(
                repeated.replace("</orders>", second.replace("연필", "비공개".repeat(34)) + "</orders>"),
                "ITEM 3번",
                "ITEM_NAME",
                "100자");
        invalidField(xml.replace("1200", "  "), "ITEM 1번", "PRICE", "비어");
        invalidField(xml.replace("SKU42", "비공개&#10;"), "ITEM 1번", "ITEM_ID", "제어 문자");
        invalidField(xml.replace("<PRICE>", "<비공개>값</비공개><PRICE>"), "ITEM 1번", "지원하지 않는");
        invalidField(
                xml.replace(
                        "</HEADER>",
                        "</HEADER><HEADER><USER_ID>demo</USER_ID>"
                                + "<NAME>비공개</NAME><ADDRESS>가상 배송지</ADDRESS></HEADER>"),
                "HEADER 2번",
                "NAME",
                "다릅니다");
        assertEquals(0, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB"));
        assertEquals(201, order(xml).statusCode());
    }

    private void invalidField(String body, String... details) throws Exception {
        var reply = order(body);
        assertEquals(400, reply.statusCode());
        var json = com.google.gson.JsonParser.parseString(reply.body()).getAsJsonObject();
        assertEquals("INVALID", json.get("status").getAsString());
        String message = json.get("message").getAsString();
        for (var detail : details) {
            assertTrue(message.contains(detail), message);
        }
        String trace = reply.headers().firstValue("X-Trace-Id").orElseThrow();
        assertTrue(lines.stream().anyMatch(line -> line.contains(trace) && line.contains(message)));
        for (var value : List.of("비공개", "가상 배송지", "SKU42", "demo")) {
            assertFalse(reply.body().contains(value));
            assertFalse(lines.stream().anyMatch(line -> line.contains(value)));
        }
    }

    private HttpResponse<String> postBytes(String contentType, byte[] bytes) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + "/orders"))
                .header("Content-Type", contentType)
                .header("Idempotency-Key", "cart-01")
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void koreanXmlAndConflictingEncoding() throws Exception {
        var korean = java.nio.charset.Charset.forName("EUC-KR");
        byte[] declared = ("<?xml version='1.0' encoding='EUC-KR'?>" + xml).getBytes(korean);
        assertEquals(201, postBytes("application/xml", declared).statusCode());
        assertEquals("가상 배송지", orders.find("A000").order().address());
        assertEquals(
                200,
                postBytes("application/xml; charset=\"euc-kr\"", xml.getBytes(korean))
                        .statusCode());
        assertEquals(200, order(xml).statusCode());
        assertEquals(400, postBytes("application/xml; charset=UTF-8", declared).statusCode());
        String ascii = "<?xml version='1.0' encoding='UTF-8'?>" + xml.replaceAll("[가-힣]", "x");
        assertEquals(
                400,
                postBytes("application/xml; charset=EUC-KR", ascii.getBytes(korean))
                        .statusCode());
        assertEquals(
                409,
                postBytes("application/xml; charset=UTF-8", ascii.getBytes(korean))
                        .statusCode());
        assertEquals(415, postBytes("application/xml; charset=latin1", declared).statusCode());
    }

    @Test
    void invalidReportKeyIsRejectedBeforeCreatingAFile() throws Exception {
        assertEquals(400, post("/exports", "", "Idempotency-Key", "../invalid").statusCode());
        try (var entries = Files.list(journal)) {
            assertEquals(1, entries.count());
        }
    }

    @Test
    void corruptJournalReturnsServiceErrorWithoutLeakingTheState() throws Exception {
        String receipt = Receipt.of("export-test", orders.applicantKey(), "bad-state");
        var directory = Files.createDirectories(journal.resolve(receipt));
        Files.writeString(directory.resolve("state"), "private state");
        var result = post("/exports", "", "Idempotency-Key", "bad-state");
        assertEquals(503, result.statusCode());
        assertTrue(result.body().contains("JOURNAL_UNAVAILABLE"));
        assertTrue(lines.contains("export " + receipt + " JOURNAL_UNAVAILABLE IOException"));
        assertFalse((result.body() + lines).contains("private state"));
    }

    @Test
    void internalArgumentErrorDoesNotBlameTheCallerOrLogTheMessage() throws Exception {
        stop();
        var exports = new ExportService(orders, journal, (id, data) -> fail(), "test", message -> {
            throw new IllegalArgumentException("private detail");
        });
        open(exports, journal.resolve("numbers"));
        var result = post("/exports", "", "Idempotency-Key", "internal");
        assertEquals(500, result.statusCode());
        String trace = result.headers().firstValue("X-Trace-Id").orElseThrow();
        assertTrue(lines.contains("api " + trace + " INTERNAL_ERROR IllegalArgumentException"));
        assertFalse((result.body() + lines).contains("private detail"));
    }

    @Test
    void closedRegistryIsReportedWithoutRevealingItsPath() throws Exception {
        orderService.close();
        var result = order(xml);
        assertEquals(503, result.statusCode());
        String trace = result.headers().firstValue("X-Trace-Id").orElseThrow();
        assertTrue(lines.contains("api " + trace + " ORDER_NUMBERS_UNAVAILABLE MVStoreException"));
        assertSkipped(result, 1);
        assertFalse((result.body() + lines).contains(journal.toString()));
        assertTrue(orders.pending(null, 10).isEmpty());
    }

    @Test
    void journalFailureAfterCommitRecoversEveryOrderByItsOriginalNumber() throws Exception {
        stop();
        var exports = new ExportService(orders, journal, (id, bytes) -> fail());
        orderService = new OrderService(orders, journal.resolve("numbers"), message -> {
            lines.add(message);
            if (message.contains(" CREATED ")) {
                orderService.close();
            }
        });
        api = new OrderController(0, orderService, exports, lines::add);
        seed(sample("A001", 3));
        var body = Files.readString(Path.of("scripts/orders.xml"));
        var reply = order(body);
        assertEquals(503, reply.statusCode());
        assertTrue(reply.body().contains("ORDER_NUMBERS_UNAVAILABLE"));
        var result = batch(reply);
        assertEquals(2, result.get("savedItems").getAsInt());
        assertEquals(2, result.getAsJsonArray("rows").size());
        assertEquals("paper", orders.find("A000").order().itemId());
        assertEquals(sample("A001", 3), orders.find("A001").order());
        assertEquals("pen", orders.find("A002").order().itemId());
        stop();
        open();
        var replay = order(body);
        assertEquals(200, replay.statusCode());
        assertEquals(
                result.toString().replace("CREATED", "REPLAY"), batch(replay).toString());
        assertEquals(3, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB"));
    }

    private static com.google.gson.JsonObject batch(HttpResponse<String> response) {
        return com.google.gson.JsonParser.parseString(response.body())
                .getAsJsonObject()
                .getAsJsonObject("batch");
    }

    @Test
    void reportRetryAndFreshQueryHaveDifferentResultsEvenWhenBothUpload() throws Exception {
        stop();
        var uploads = new java.util.ArrayList<String>();
        open(
                new ExportService(orders, journal, (id, bytes) -> {
                    uploads.add(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                    return uploads.size() == 1 ? Upload.Outcome.NOT_STARTED : Upload.Outcome.SENT;
                }),
                journal.resolve("numbers"));
        assertEquals(201, order(xml, "first").statusCode());
        var failed = post("/exports", "", "Idempotency-Key", "before");
        assertEquals(503, failed.statusCode());
        assertTrue(failed.body().contains("READY"));
        assertEquals(201, order(xml, "later").statusCode());

        var retry = reportResult("before", 201, "RETRIED");
        assertTrue(retry.get("message").getAsString().contains("처음"));
        var replay = reportResult("before", 200, "REPLAYED");
        assertEquals(retry.get("receipt"), replay.get("receipt"));
        var fresh = reportResult("after", 201, "GENERATED");
        assertNotEquals(retry.get("receipt"), fresh.get("receipt"));
        assertEquals(3, uploads.size());
        assertEquals(uploads.get(0), uploads.get(1));
        assertFalse(uploads.get(1).contains(",A001,"));
        assertTrue(uploads.get(2).contains(",A000,"));
        assertTrue(uploads.get(2).contains(",A001,"));
    }

    private com.google.gson.JsonObject reportResult(String key, int expectedCode, String action) throws Exception {
        var response = post("/exports", "", "Idempotency-Key", key);
        assertEquals(expectedCode, response.statusCode());
        var body = com.google.gson.JsonParser.parseString(response.body()).getAsJsonObject();
        assertEquals("SENT", body.get("status").getAsString());
        assertTrue(body.has("reportAction"));
        assertEquals(action, body.get("reportAction").getAsString());
        return body;
    }

    @Test
    void reportDataProblemIsTraceable() throws Exception {
        seed(new Order("Z001", null, null, null, null, null, "9"));
        var result = post("/exports", "", "Idempotency-Key", "missing");
        assertEquals(422, result.statusCode());
        assertTrue(result.body().contains("INVALID_REPORT_ROW"));
        assertTrue(result.body().contains(Receipt.of("export-test", orders.applicantKey(), "missing")));
    }

    @Test
    void spreadsheetEscapingAppliesOnlyToTheCsv() throws Exception {
        String input = xml.replace("SKU42", "+KIT,42").replace("1200", " =1+2");
        assertEquals(201, order(input).statusCode());
        assertEquals(200, order(input).statusCode());
        var stored = orders.find("A000").order();
        assertEquals("+KIT,42", stored.itemId());
        assertEquals(" =1+2", stored.price());

        assertEquals(201, post("/exports", "", "Idempotency-Key", "quoted").statusCode());
        String receipt = Receipt.of("export-test", orders.applicantKey(), "quoted");
        String csv = Files.readString(journal.resolve(receipt).resolve("snapshot.csv"));
        assertTrue(csv.endsWith(",A000,\"\t+KIT,42\",\"\t =1+2\"\r\n"));
        assertEquals(stored, orders.find("A000").order());
    }

    @Test
    void preservesIdentifiersAndPriceWithoutNumericConversion() throws Exception {
        var prices = java.util.List.of("0", "-1", "0012.50", "1,000");
        for (int i = 0; i < prices.size(); i++) {
            var price = prices.get(i);
            String input = xml.replace("demo", "고객 1")
                    .replace("SKU42", "품목/42")
                    .replace("1200", price)
                    .replace("가상 배송지", "가상 배송지 ");
            assertEquals(201, order(input, "price:" + i).statusCode());
            var stored = orders.find("A00" + i).order();
            assertEquals(price, stored.price());
            assertEquals("가상 배송지 ", stored.address());
            assertEquals("품목/42", stored.itemId());
        }
    }

    private void blockUploads(CountDownLatch entered, CountDownLatch release, AtomicInteger attempts) throws Exception {
        stop();
        var blocked = new ExportService(orders, journal, (id, data) -> {
            attempts.incrementAndGet();
            entered.countDown();
            try {
                assertTrue(release.await(8, TimeUnit.SECONDS));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(stopped);
            }
            return Upload.Outcome.SENT;
        });
        open(blocked, journal.resolve("numbers"));
    }

    @Test
    void shutdownFinishesActiveUploadBeforeReopeningTheJournal() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        blockUploads(entered, release, attempts);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var response = pool.submit(() -> post("/exports", "", "Idempotency-Key", "closing"));
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            var stopped = pool.submit(this::stop);
            assertThrows(TimeoutException.class, () -> stopped.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            assertEquals(201, response.get(4, TimeUnit.SECONDS).statusCode());
            stopped.get(4, TimeUnit.SECONDS);
            open();
            assertEquals(200, post("/exports", "", "Idempotency-Key", "closing").statusCode());
            assertEquals(1, attempts.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void stalledFtpLeavesCapacityForOrderService() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        blockUploads(entered, release, attempts);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> post("/exports", "", "Idempotency-Key", "alpha"));
            var second = pool.submit(() -> post("/exports", "", "Idempotency-Key", "beta"));
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            var busy = post("/exports", "", "Idempotency-Key", "alpha");
            assertEquals(503, busy.statusCode());
            assertEquals("2", busy.headers().firstValue("Retry-After").orElseThrow());
            assertEquals(201, order(xml).statusCode());
            assertEquals(200, order(xml).statusCode());
            var lookup = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + "/orders/A000"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            assertEquals(
                    200,
                    CLIENT.send(lookup, HttpResponse.BodyHandlers.discarding()).statusCode());
            release.countDown();
            assertEquals(201, first.get().statusCode());
            assertEquals(201, second.get().statusCode());
            assertEquals(200, post("/exports", "", "Idempotency-Key", "alpha").statusCode());
            assertEquals(2, attempts.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void joinsFragmentsByUserAndReportsUnmatchedRows() throws Exception {
        var header = "<HEADER><USER_ID>u1</USER_ID><NAME>가상</NAME><ADDRESS>배송지</ADDRESS></HEADER>";
        var item =
                "<ITEM><USER_ID>u1</USER_ID><ITEM_ID>book</ITEM_ID><ITEM_NAME>책</ITEM_NAME><PRICE>3000</PRICE></ITEM>";
        var fragments = item + header.replace("u1", "u2") + item.replace("u1", "u3") + header;
        var reply = postBytes(
                "application/xml; charset=EUC-KR", fragments.getBytes(java.nio.charset.Charset.forName("EUC-KR")));
        assertEquals(201, reply.statusCode());
        var parsed = com.google.gson.JsonParser.parseString(reply.body()).getAsJsonObject();
        assertEquals("ACCEPTED_WITH_WARNINGS", parsed.get("status").getAsString());
        assertFalse(parsed.has("orderResult"));
        var orderResult = parsed.getAsJsonObject("batch");
        assertEquals(1, orderResult.get("unmatchedItems").getAsInt());
        assertEquals(1, orderResult.get("unusedHeaders").getAsInt());
        var issues = orderResult.getAsJsonArray("issues");
        assertEquals(2, issues.size());
        assertEquals(
                "MISSING_HEADER", issues.get(0).getAsJsonObject().get("code").getAsString());
        assertEquals(2, issues.get(0).getAsJsonObject().get("index").getAsInt());
        assertEquals(
                "UNUSED_HEADER", issues.get(1).getAsJsonObject().get("code").getAsString());
        assertEquals(1, issues.get(1).getAsJsonObject().get("index").getAsInt());
        assertEquals(
                1,
                orderResult
                        .getAsJsonArray("rows")
                        .get(0)
                        .getAsJsonObject()
                        .get("itemIndex")
                        .getAsInt());
        String trace = reply.headers().firstValue("X-Trace-Id").orElseThrow();
        String summary = parsed.get("message").getAsString();
        assertTrue(summary.contains("1건은 배송 보류"));
        assertTrue(summary.contains("고객 정보가 1건"));
        assertTrue(lines.stream().anyMatch(line -> line.contains(trace) && line.endsWith(summary)));
        for (var issue : issues) {
            var detail = issue.getAsJsonObject();
            String reason = detail.get("message").getAsString();
            assertFalse(reason.isBlank());
            assertTrue(
                    lines.contains("order " + trace + " " + detail.get("code").getAsString() + " index="
                            + detail.get("index").getAsInt() + " " + reason));
        }
        assertFalse(reply.body().contains("book"));
        assertFalse(reply.body().contains("u3"));
        var id = orderResult
                .getAsJsonArray("rows")
                .get(0)
                .getAsJsonObject()
                .get("orderId")
                .getAsString();
        assertTrue(id.matches("[A-Z][0-9]{3}"));
        assertEquals("가상", orders.find(id).order().name());
        assertEquals(1, orders.pending(null, 10).size());
        assertEquals(200, order(fragments).statusCode());
        assertEquals(409, order(fragments.replace("u3", "other")).statusCode());
        assertEquals(409, order(header + item).statusCode());
        assertEquals(409, order(header + item.replace("3000", "3200")).statusCode());
        assertEquals(2, orderResult.get("totalItems").getAsInt());
        assertEquals(2, orderResult.get("savedItems").getAsInt());
        var missing = orders.find("A001");
        assertEquals("u3", missing.order().userId());
        assertEquals("book", missing.order().itemId());
        assertEquals("3000", missing.order().price());
        assertNull(missing.order().name());
        assertNull(missing.order().address());
        assertEquals(OrderRepository.Status.BLOCKED, missing.state());
        assertEquals(201, order(item, "only-item").statusCode());
        assertEquals(OrderRepository.Status.BLOCKED, orders.find("A002").state());
        assertEquals(422, order(header, "only-header").statusCode());
        assertFalse(String.join(" ", lines).contains("배송지"));
    }

    @Test
    void orderRequestValidatesAllFieldsBeforeSavingAndReplaysByKey() throws Exception {
        String body = Files.readString(Path.of("scripts/orders.xml"));
        assertEquals(400, order(body.replace("16000", "")).statusCode());
        assertEquals(400, order(body.replace(">pen<", "><")).statusCode());
        assertEquals(
                400, order(body.replace("</orders>", "<!DOCTYPE x></orders>")).statusCode());
        assertTrue(orders.pending(null, 1).isEmpty());
        assertEquals(201, order(body).statusCode());
        assertEquals(200, order(body).statusCode());
        assertEquals(
                201,
                post("/orders", body, "Content-Type", "application/xml", "Idempotency-Key", "next")
                        .statusCode());
        assertEquals(4, orders.pending(null, 10).size());
    }

    @Test
    void everyRepeatedItemIsANewOrderAndOneRequestCanOnlyWinOnce() throws Exception {
        String item = xml.substring(xml.indexOf("<ITEM>"), xml.indexOf("</ITEM>") + 7);
        String body = xml.replace(item, item + item + item.replace("1200", "0"));
        var replies = race(12, i -> order(body));
        assertEquals(1, replies.stream().filter(r -> r.statusCode() == 201).count());
        assertEquals(11, replies.stream().filter(r -> r.statusCode() == 200).count());
        assertEquals("1200", orders.find("A000").order().price());
        assertEquals("1200", orders.find("A001").order().price());
        assertEquals("0", orders.find("A002").order().price());
        stop();
        open();
        var replay = order(body);
        assertEquals(200, replay.statusCode());
        assertTrue(replies.stream()
                .allMatch(r -> batch(r).toString()
                        .replace("CREATED", "REPLAY")
                        .equals(batch(replay).toString())));
        assertEquals(409, order(xml).statusCode());
        assertEquals(3, orders.pending(null, 10).size());
        assertEquals(201, order(body, "another").statusCode());
        assertEquals(6, orders.pending(null, 10).size());
    }

    @Test
    void competingFilesCannotMixTheirItems() throws Exception {
        String body = Files.readString(Path.of("scripts/orders.xml"));
        String other = body.replace("pen", "pencil").replace("paper", "book");
        var replies = race(12, i -> order(i % 2 == 0 ? body : other));
        assertEquals(1, replies.stream().filter(r -> r.statusCode() == 201).count());
        assertEquals(5, replies.stream().filter(r -> r.statusCode() == 200).count());
        assertEquals(6, replies.stream().filter(r -> r.statusCode() == 409).count());
        assertEquals(2, orders.pending(null, 4).size());
        var expected = replies.get(0).statusCode() == 409
                ? java.util.List.of("book", "pencil")
                : java.util.List.of("paper", "pen");
        assertEquals(
                expected,
                java.util.List.of(
                        orders.find("A000").order().itemId(),
                        orders.find("A001").order().itemId()));
    }

    @Test
    void sameOrderContentsDoNotMakeDifferentRequestKeysReplays() throws Exception {
        // API가 시작한 뒤 다른 작성자가 첫 번호를 사용한 경우도 처리한다.
        var existing = new OrderXmlParser()
                .parse(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8), null)
                .lines()
                .get(0)
                .order("A000");
        seed(existing);
        var concurrent = race(
                12,
                i -> post("/orders", xml, "Content-Type", "application/xml", "Idempotency-Key", "purchase-" + i % 4));
        assertEquals(4, concurrent.stream().filter(r -> r.statusCode() == 201).count());
        assertEquals(8, concurrent.stream().filter(r -> r.statusCode() == 200).count());
        assertEquals(5, orders.pending(null, 10).size());
        assertEquals(existing, orders.find("A000").order());
        stop();
        open();
        for (int i = 0; i < 4; i++) {
            var replay = post("/orders", xml, "Content-Type", "application/xml", "Idempotency-Key", "purchase-" + i);
            assertEquals(200, replay.statusCode());
            assertEquals(
                    batch(concurrent.get(i)).toString().replace("CREATED", "REPLAY"),
                    batch(replay).toString());
        }
        assertEquals(5, orders.pending(null, 10).size());
    }

    @Test
    void changedRequestCannotAppendRowsAndNewRequestSkipsConsecutiveCollisions() throws Exception {
        assertEquals(201, order(xml).statusCode());
        var first = orders.find("A000");
        seed(sample("A001", 1));
        seed(sample("A002", 2));
        String extra = "<ITEM><USER_ID>demo</USER_ID><ITEM_ID>SKU43</ITEM_ID>"
                + "<ITEM_NAME>노트</ITEM_NAME><PRICE>2000</PRICE></ITEM>";
        var requestXml = xml.replace("</orders>", extra + "</orders>");
        assertEquals(409, order(requestXml).statusCode());
        assertNull(orders.find("A003"));
        var response = order(requestXml, "new");
        assertEquals(201, response.statusCode());
        assertEquals(first, orders.find("A000"));
        assertEquals(sample("A001", 1), orders.find("A001").order());
        assertEquals(sample("A002", 2), orders.find("A002").order());
        assertEquals("SKU42", orders.find("A003").order().itemId());
        assertEquals("SKU43", orders.find("A004").order().itemId());
        stop();
        open();
        assertEquals(409, order(requestXml).statusCode());
        var replay = order(requestXml, "new");
        assertEquals(200, replay.statusCode());
        assertEquals(
                batch(response).toString().replace("CREATED", "REPLAY"),
                batch(replay).toString());
        assertEquals(5, orders.pending(null, 6).size());
    }

    @Test
    void confirmedNumberStillChecksTheStoredOrderOnRetry() throws Exception {
        assertEquals(201, order(xml).statusCode());
        orders.db().transaction(c -> {
            try (var update = c.prepareStatement("UPDATE ORDER_TB SET PRICE='1300' WHERE ORDER_ID='A000'")) {
                return update.executeUpdate();
            }
        });
        assertEquals(409, order(xml).statusCode());
        assertEquals(409, order(xml.replace("1200", "1300")).statusCode());
        stop();
        open();
        assertEquals(409, order(xml).statusCode());
        assertEquals(409, order(xml.replace("1200", "1300")).statusCode());
        orders.db().transaction(c -> update(c, "UPDATE ORDER_TB SET ITEM_ID='other' WHERE ORDER_ID='A000'"));
        assertEquals(409, order(xml).statusCode());
        stop();
        open();
        assertEquals(409, order(xml).statusCode());
        assertEquals(1, orders.pending(null, 2).size());
    }

    @Test
    void missingConfirmedOrderIsNeverRecreatedAfterRestore() throws Exception {
        assertEquals(201, order(xml).statusCode());
        orders.db().transaction(c -> update(c, "DELETE FROM ORDER_TB"));
        for (var input : new String[] {xml, xml.replace("1200", "1500")}) {
            var result = order(input);
            assertEquals(409, result.statusCode());
            assertTrue(result.body().contains(input.equals(xml) ? "ORDER_HISTORY_MISSING" : "CONFLICT"));
            assertNull(orders.find("A000"));
            stop();
            open();
        }
        assertEquals(201, order(xml.replace("SKU42", "SKU43"), "new").statusCode());
        assertEquals("SKU43", orders.find("A001").order().itemId());
    }

    @Test
    void failedConnectionDoesNotSpendANumber() throws Exception {
        stop();
        var ds = new org.h2.jdbcx.JdbcDataSource();
        try (var db = TestDatabases.memory(ds, "orders");
                var offline = new OrderService(
                        new OrderRepository(db, orders.applicantKey()), journal.resolve("numbers"), lines::add)) {
            ds.setURL("jdbc:h2:mem:absent;IFEXISTS=TRUE");
            var input = new OrderXmlParser().parse(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8), null);
            for (int n = 0; n < 3; n++) {
                var row =
                        offline.accept(input, "unavailable-" + n, "test").rows().get(0);
                assertEquals(Order.Outcome.ORDER_ACCEPT_ERROR, row.status());
                assertNull(row.orderId());
            }
        }
        open();
        assertEquals(201, order(xml).statusCode());
        assertEquals("SKU42", orders.find("A000").order().itemId());
        assertEquals(200, order(xml).statusCode());
    }

    @Test
    void lastItemFailureRollsBackTheWholeRequestBeforeDelivery() throws Exception {
        var body = Files.readString(Path.of("scripts/orders.xml"));
        orders.db()
                .transaction(
                        c -> update(c, "ALTER TABLE ORDER_TB ADD CONSTRAINT reject_last CHECK (ITEM_ID <> 'pen')"));
        var failed = order(body);
        assertEquals(503, failed.statusCode());
        assertEquals(0, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB"));
        assertFalse(failed.body().contains("CREATED"));
        assertFalse(lines.stream().anyMatch(line -> line.contains(" CREATED ")));
        orders.db().transaction(c -> update(c, "ALTER TABLE ORDER_TB DROP CONSTRAINT reject_last"));
        stop();
        open();
        assertEquals(201, order(body).statusCode());
        assertEquals(200, order(body).statusCode());
        assertEquals(2, orders.pending(null, 10).size());
    }

    @Test
    void rolledBackRequestReturnsEveryReservationAndCanBeRetriedAfterRestart() throws Exception {
        String requestXml = Files.readString(Path.of("scripts/orders.xml"));
        // 첫 행이 실패하면 드라이버가 뒤 행을 실행해도 전체를 롤백해야 한다.
        orders.db()
                .transaction(
                        c -> update(c, "ALTER TABLE ORDER_TB ADD CONSTRAINT reject_paper CHECK (ITEM_ID <> 'paper')"));
        var interrupted = order(requestXml);
        assertEquals(503, interrupted.statusCode());
        assertTrue(interrupted.body().contains("ORDER_ACCEPT_ERROR"));
        assertEquals(0, batch(interrupted).get("savedItems").getAsInt());
        assertTrue(interrupted.body().contains("ROLLED_BACK"));
        assertTrue(orders.pending(null, 10).isEmpty());
        orders.db().transaction(c -> update(c, "ALTER TABLE ORDER_TB DROP CONSTRAINT reject_paper"));
        stop();
        open();
        assertEquals(409, order(xml).statusCode());
        assertEquals(201, order(xml, "other").statusCode());
        assertEquals("SKU42", orders.find("A000").order().itemId());
        assertEquals(201, order(requestXml).statusCode());
        assertEquals("paper", orders.find("A001").order().itemId());
        assertEquals("pen", orders.find("A002").order().itemId());
        assertEquals(200, order(requestXml).statusCode());
        assertEquals(3, orders.pending(null, 10).size());
    }

    private void assertSkipped(HttpResponse<String> reply, int index) {
        var body = com.google.gson.JsonParser.parseString(reply.body()).getAsJsonObject();
        var issues = body.getAsJsonObject("batch").getAsJsonArray("issues");
        var skipped = issues.asList().stream()
                .map(element -> element.getAsJsonObject())
                .filter(issue -> "NOT_PROCESSED".equals(issue.get("code").getAsString()))
                .map(issue -> issue.get("index").getAsInt())
                .toList();
        assertEquals(java.util.List.of(index), skipped);
        var trace = reply.headers().firstValue("X-Trace-Id").orElseThrow();
        assertTrue(
                lines.stream().anyMatch(s -> s.startsWith("order " + trace + " NOT_PROCESSED index=" + index + " ")));
    }

    @Test
    void blockedItemAndDeliverableItemsRollBackTogether() throws Exception {
        orders.db()
                .transaction(c -> update(c, "ALTER TABLE ORDER_TB ADD CONSTRAINT reject_b CHECK (ITEM_ID <> 'SKU43')"));
        var item = xml.substring(xml.indexOf("<ITEM>"), xml.indexOf("</ITEM>") + 7);
        var body = xml.replace(item, item.replace("demo", "other") + item.replace("SKU42", "SKU43") + item);
        var response = order(body);
        assertEquals(503, response.statusCode());
        var result = batch(response);
        assertEquals(3, result.get("totalItems").getAsInt());
        assertEquals(0, result.get("savedItems").getAsInt());
        assertEquals(1, result.get("unmatchedItems").getAsInt());
        assertEquals(
                1,
                result.getAsJsonArray("issues")
                        .get(0)
                        .getAsJsonObject()
                        .get("index")
                        .getAsInt());
        assertEquals("ORDER_ACCEPT_ERROR", result.get("failure").getAsString());
        var rows = result.getAsJsonArray("rows");
        assertEquals(3, rows.size());
        assertEquals("ROLLED_BACK", rows.get(0).getAsJsonObject().get("status").getAsString());
        assertEquals(
                "ORDER_ACCEPT_ERROR",
                rows.get(1).getAsJsonObject().get("status").getAsString());
        assertEquals("ROLLED_BACK", rows.get(2).getAsJsonObject().get("status").getAsString());
        assertEquals(0, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB"));
    }

    @Test
    void existingProductsNeverBlockANewPurchaseWithoutLocalHistory() throws Exception {
        assertEquals(201, order(xml).statusCode());
        stop();
        open(
                new ExportService(orders, journal, (id, bytes) -> Upload.Outcome.SENT),
                journal.resolve("different-machine"));
        assertEquals(201, order(xml, "new").statusCode());
        assertEquals("SKU42", orders.find("A001").order().itemId());
        assertEquals(200, order(xml, "new").statusCode());
        stop();
        open();
        assertEquals(200, order(xml).statusCode());
        assertEquals(2, orders.pending(null, 10).size());
    }

    private void leaveNumbers(int count) throws Exception {
        stop();
        reserveAllBut(journal.resolve("numbers"), count);
        open();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void collisionAtCapacityRollsBackEveryNewOrderEvenAfterRestart(boolean sameItem) throws Exception {
        leaveNumbers(2);
        var other = sameItem ? new Order("Z999", "demo", "SKU43", "테스트", "가상 배송지", "노트", "1000") : sample("Z999", 1);
        seed(other);
        String firstItem = "<ITEM><USER_ID>demo</USER_ID><ITEM_ID>SKU43</ITEM_ID>"
                + "<ITEM_NAME>노트</ITEM_NAME><PRICE>2000</PRICE></ITEM>";
        String body = xml.replace("</orders>", firstItem + "</orders>");
        var first = order(body);
        assertEquals(409, first.statusCode());
        var json = com.google.gson.JsonParser.parseString(first.body()).getAsJsonObject();
        assertEquals("ORDER_NUMBERS_EXHAUSTED", json.get("status").getAsString());
        var orderResult = json.getAsJsonObject("batch");
        assertEquals(0, orderResult.get("savedItems").getAsInt());
        assertNull(orders.find("Z998"));
        stop();
        open();
        var retry = order(body);
        assertEquals(409, retry.statusCode());
        assertEquals(first.body(), retry.body());
        assertEquals(409, order(body.replace("1200", "1300")).statusCode());
        assertNull(orders.find("Z998"));
        assertEquals(other, orders.find("Z999").order());
        assertEquals(1, orders.pending(null, 3).size());
        assertEquals(201, order(xml, "single").statusCode());
        assertEquals("SKU42", orders.find("Z998").order().itemId());
    }

    @Test
    void collisionReleasesUnusedReservationsAndPreservesInputIssues() throws Exception {
        leaveNumbers(4);
        seed(sample("Z998", 1));
        String item = "<ITEM><USER_ID>demo</USER_ID><ITEM_ID>SKU43</ITEM_ID>"
                + "<ITEM_NAME>노트</ITEM_NAME><PRICE>2000</PRICE></ITEM>";
        String body = xml.replace(
                "</orders>", item + item.replace("SKU43", "SKU44") + item.replace(">demo<", ">other<") + "</orders>");
        var reply = order(body);
        assertEquals(409, reply.statusCode());
        assertTrue(reply.body().contains("MISSING_HEADER"));
        assertTrue(reply.body().contains("ORDER_NUMBERS_EXHAUSTED"));
        assertEquals(0, batch(reply).get("savedItems").getAsInt());
        assertNull(orders.find("Z999"));
        assertEquals(201, order(xml.replace("SKU42", "SKU44"), "new").statusCode());
        assertEquals("SKU44", orders.find("Z996").order().itemId());
    }

    @Test
    void noCapacityLeavesExistingOrdersIntactAndStillReplayable() throws Exception {
        leaveNumbers(1);
        assertEquals(201, order(xml).statusCode());
        var reply = post("/orders", xml, "Content-Type", "application/xml", "Idempotency-Key", "extra");
        assertEquals(409, reply.statusCode());
        assertTrue(reply.body().contains("ORDER_NUMBERS_EXHAUSTED"));
        assertEquals(200, order(xml).statusCode());
        assertEquals(1, orders.pending(null, 2).size());
    }

    @Test
    void allowsIdenticalHeadersButRejectsConflictingCustomerDetails() throws Exception {
        String header = xml.lines()
                .filter(line -> line.contains("<HEADER>"))
                .findFirst()
                .orElseThrow();
        assertEquals(
                400,
                order(xml.replace(header, header + header.replace("테스트", "다른 이름")))
                        .statusCode());
        assertEquals(400, order(xml.replace("ITEM_NAME", "UNKNOWN")).statusCode());
        assertEquals(201, order(xml.replace(header, header + header)).statusCode());
        assertNotNull(orders.find("A000"));
    }

    @Test
    void swappingItemsWithTheSameKeyIsAConflict() throws Exception {
        String body = Files.readString(Path.of("scripts/orders.xml"));
        var fields = body.lines().filter(line -> line.contains("<ITEM>")).toList();
        var first = order(body);
        var swapped = order(body.replace(fields.get(0), "TEMP")
                .replace(fields.get(1), fields.get(0))
                .replace("TEMP", fields.get(1)));
        assertEquals(201, first.statusCode());
        assertEquals(409, swapped.statusCode());
        assertEquals(
                batch(first).toString().replace("CREATED", "REPLAY"),
                batch(order(body)).toString());
        assertEquals(2, orders.pending(null, 10).size());
    }

    @Test
    void malformedUtf8() throws Exception {
        var parser = new OrderXmlParser();
        assertThrows(IllegalArgumentException.class, () -> parser.parse(new byte[] {-61, -1}, null));
    }
}
