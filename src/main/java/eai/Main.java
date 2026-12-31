package eai;

import eai.controller.OrderController;
import eai.job.ShipmentSyncJob;
import eai.model.Receipt;
import eai.parser.AccessResponseParser;
import eai.parser.AccessResponseParser.Endpoint;
import eai.parser.AccessResponseParser.Settings;
import eai.repository.Database;
import eai.repository.OrderRepository;
import eai.repository.ShipmentRepository;
import eai.service.export.ExportService;
import eai.service.export.Upload;
import eai.service.order.OrderService;
import java.io.IOException;
import java.net.BindException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.xml.parsers.ParserConfigurationException;
import org.h2.api.ErrorCode;
import org.h2.mvstore.DataUtils;
import org.h2.mvstore.MVStoreException;

public final class Main {
    private static final Path ROOT = Path.of("run");

    private static String env(String key, String fallback) {
        return System.getenv().getOrDefault("ORDER_EAI_" + key, fallback);
    }

    private static String required(String key) {
        String value = env(key, "");
        if (value.isBlank()) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static Endpoint local(String side) {
        return new Endpoint(
                "127.0.0.1",
                Integer.parseInt(required(side + "_PORT")),
                required(side + "_USER"),
                required(side + "_PASSWORD"),
                side.equals("FTP") ? "" : required(side + "_SERVICE"));
    }

    static Settings localSettings() {
        var ftp = switch (env("UPLOAD", "directory")) {
            case "directory" -> null;
            case "local-ftp" -> local("FTP");
            default -> throw new IllegalArgumentException();
        };
        return switch (env("DB", "embedded")) {
            case "embedded" -> new Settings(env("APPLICANT_KEY", "demo"), null, null, ftp);
            case "local-oracle" -> new Settings(required("APPLICANT_KEY"), local("ORDERS"), local("SHIPMENTS"), ftp);
            default -> throw new IllegalArgumentException();
        };
    }

    static final Runtime.Version MINIMUM_JDK = Runtime.Version.parse("17.0.21.1");

    static boolean supported(Runtime.Version version) {
        return version.feature() == MINIMUM_JDK.feature()
                && version.pre().isEmpty()
                && version.compareToIgnoreOptional(MINIMUM_JDK) >= 0;
    }

    public static void main(String[] args) {
        if (!supported(Runtime.version())) {
            System.err.println("JDK 17 정식 버전 " + MINIMUM_JDK + " 이상으로 실행하세요.");
            System.exit(1);
        }
        try {
            if (args.length == 0) {
                run(localSettings());
            } else if (args.length == 1 && (args[0].equals("--check-settings") || args[0].equals("--connect"))) {
                boolean check = args[0].equals("--check-settings");
                var settings = AccessResponseParser.read(System.in);
                if (!check || !env("ORDERS_TARGET", "").isBlank()) {
                    settings.orders().checkDestination(required("ORDERS_TARGET"));
                    settings.shipments().checkDestination(required("SHIPPING_TARGET"));
                    settings.ftp().checkDestination(required("FTP_TARGET"));
                }
                if (check) {
                    System.out.println("접속 정보와 주문 XML을 확인했습니다. 서버에는 접속하지 않았습니다.");
                    return;
                }
                run(settings);
            } else {
                throw new IllegalArgumentException();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException
                | SQLException
                | GeneralSecurityException
                | ParserConfigurationException
                | RuntimeException failure) {
            System.err.println(startupMessage(failure));
            System.exit(1);
        }
    }

    private static String startupMessage(Exception failure) {
        if (failure instanceof OrderService.IncompatibleHistory) {
            return "요청별 주문번호 기록이 필요합니다. local/run/numbers를 지우지 말고 기존 주문과 배정 기록을 대조하세요.";
        }
        if (failure instanceof MVStoreException store && store.getErrorCode() == DataUtils.ERROR_FILE_LOCKED) {
            return "다른 앱이 주문번호 기록을 사용 중입니다. 실행 중인 앱을 먼저 종료하세요.";
        }
        if (failure instanceof SQLException sql && sql.getErrorCode() == ErrorCode.DATABASE_ALREADY_OPEN_1) {
            return "다른 앱이 내장 DB를 사용 중입니다. 실행 중인 앱을 먼저 종료하세요.";
        }
        if (failure instanceof GeneralSecurityException) {
            return "발급 정보를 복호화할 수 없습니다. 전화번호의 하이픈과 발급 응답을 확인하세요.";
        }
        if (failure instanceof BindException) {
            return "HTTP 포트를 열 수 없습니다. 다른 실행 중인 앱과 ORDER_EAI_PORT를 확인하세요.";
        }
        if (failure instanceof SQLException sql) {
            return "DB 연결 또는 초기화에 실패했습니다. 접속 권한과 네트워크를 확인하세요. " + Database.errorCode(sql);
        }
        if (failure instanceof IllegalArgumentException) {
            return "발급 응답의 주문 XML과 .env.local의 접속 대상이 올바른지 확인하세요.";
        }
        return "서버를 시작할 수 없습니다. 실행 폴더와 설정을 확인하세요.";
    }

    record Stores(Database orders, Database shipments) implements AutoCloseable {
        @Override
        public void close() throws SQLException {
            try (orders) {
                shipments.close();
            }
        }
    }

    static Stores databases(Settings settings) throws SQLException {
        var source = settings.orders();
        var target = settings.shipments();
        // 같은 Oracle에 접속해도 주문과 배송의 연결 풀과 커밋은 분리한다.
        var orders = source == null
                ? Database.embedded(ROOT.resolve("orders"), "orders")
                : Database.pooledOracle(source, 10);
        try {
            // 기존 H2 파일을 계속 사용한다. SQL 리소스 이름과 저장 경로는 별개다.
            var shipments = target == null
                    ? Database.embedded(ROOT.resolve("shipping"), "shipments")
                    : Database.pooledOracle(target, 2);
            return new Stores(orders, shipments);
        } catch (SQLException | RuntimeException failure) {
            try {
                orders.close();
            } catch (SQLException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    private static ExportService exports(OrderRepository orders, String sourceId, Endpoint ftp, Consumer<String> audit)
            throws IOException {
        String name = ftp == null ? "" : required("APPLICANT_NAME");
        Upload upload = ftp == null
                ? Upload.directory(ROOT.resolve("outbox"))
                : Upload.ftp(ftp, name, Duration.ofSeconds(15), audit);
        String destination = ftp == null ? "directory" : ftp.identity() + "\0" + name;
        String environment = Receipt.of("environment", sourceId, destination);
        return new ExportService(orders, ROOT.resolve("exports"), upload, environment, audit);
    }

    private static void run(Settings settings)
            throws SQLException, IOException, InterruptedException, ParserConfigurationException {
        Files.createDirectories(ROOT);
        var done = new CountDownLatch(1);
        Consumer<String> audit = line -> System.out.println(Instant.now() + " " + line);
        String sourceId =
                settings.orders() == null ? "embedded" : settings.orders().identity();
        Path numberDir = ROOT.resolve("numbers").resolve(sourceId);
        try (var db = databases(settings)) {
            var orders = new OrderRepository(db.orders(), settings.applicantKey());
            var exports = exports(orders, sourceId, settings.ftp(), audit);
            try (var orderService = new OrderService(orders, numberDir, audit)) {
                serve(orders, new ShipmentRepository(db.shipments()), exports, orderService, audit, done);
            }
        } finally {
            done.countDown();
        }
    }

    private static void serve(
            OrderRepository orders,
            ShipmentRepository shipments,
            ExportService exports,
            OrderService orderService,
            Consumer<String> audit,
            CountDownLatch done)
            throws IOException, InterruptedException, ParserConfigurationException {
        int port = Integer.parseInt(env("PORT", "0"));
        int seconds = Integer.parseInt(env("PERIOD", "2"));
        var stop = new CountDownLatch(1);
        var timer = Executors.newSingleThreadScheduledExecutor();
        try (var api = new OrderController(port, orderService, exports, audit)) {
            timer.scheduleWithFixedDelay(
                    new ShipmentSyncJob(orders, shipments::ensure, audit), 0, seconds, TimeUnit.SECONDS);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stop.countDown();
                try {
                    if (!done.await(OrderController.DRAIN_SECONDS + 10, TimeUnit.SECONDS)) {
                        audit.accept("shutdown TIMEOUT 종료 대기 시간이 지났습니다.");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            System.out.println("Listening on http://127.0.0.1:" + api.port());
            stop.await();
            timer.shutdown();
        } finally {
            timer.shutdownNow();
            if (!timer.awaitTermination(3, TimeUnit.SECONDS)) {
                audit.accept("shipment STOP_TIMEOUT 배송 작업이 종료되지 않았습니다. 다음 실행 전에 처리 결과를 확인하세요.");
            }
        }
    }
}
