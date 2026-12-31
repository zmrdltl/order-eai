package eai;

import static org.junit.jupiter.api.Assertions.*;

import eai.controller.OrderController;
import eai.job.ShipmentSyncJob;
import eai.model.Order;
import eai.repository.Database;
import eai.repository.OrderRepository;
import eai.repository.ShipmentRepository;
import eai.repository.TestDatabases;
import eai.service.export.ExportService;
import eai.service.order.OrderService;
import eai.service.order.OrderTestSupport;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LoadCheck {
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    @Timeout(240)
    void measure(@TempDir Path root) throws Exception {
        for (int workers : new int[] {1, 8, 32}) {
            try (var source = Database.embedded(root.resolve("source" + workers), "orders");
                    var target = Database.embedded(root.resolve("target" + workers), "shipments")) {
                var orders = new OrderRepository(source, "load");
                var shipments = new ShipmentRepository(target);
                try (var orderService = new OrderService(orders, root.resolve("numbers-" + workers), ignored -> {});
                        var api = new OrderController(
                                0,
                                orderService,
                                new ExportService(orders, root.resolve("exports"), (key, csv) -> fail()),
                                ignored -> {})) {
                    measureStage(api, workers, orders, shipments, 1200, "H2");
                }
            }
        }
    }

    void measureStage(
            OrderController api,
            int workers,
            OrderRepository orders,
            ShipmentRepository shipments,
            int size,
            String mode)
            throws Exception {
        int warmup = size / 12;
        int expectedRows = warmup + 1 + size * 6 / 10;
        URI uri = URI.create("http://127.0.0.1:" + api.port() + "/orders");
        String sample = OrderTestSupport.XML;
        assertEquals(201, send(request(uri, sample, "control")));
        for (int i = 0; i < warmup; i++) {
            assertEquals(201, send(request(uri, sample, "warmup-" + i)));
        }
        var inputs = new HttpRequest[size];
        var expected = new int[size];
        int unique = 0;
        for (int i = 0; i < size; i++) {
            int slot = i % 10;
            expected[i] = slot < 6 ? 201 : slot < 9 ? 200 : 409;
            inputs[i] = switch (expected[i]) {
                case 201 -> request(uri, sample, "new-" + unique++);
                case 200 -> request(uri, sample, "control");
                default -> request(uri, sample.replace("1200", "1201"), "control");
            };
        }
        var latency = new long[size];
        var actual = new int[size];
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        var cursor = new AtomicInteger();
        var pool = Executors.newFixedThreadPool(workers);
        long elapsed;
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int n; (n = cursor.getAndIncrement()) < size; ) {
                        long begin = System.nanoTime();
                        actual[n] = send(inputs[n]);
                        latency[n] = System.nanoTime() - begin;
                    }
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            long begin = System.nanoTime();
            start.countDown();
            for (var f : futures) {
                f.get(90, TimeUnit.SECONDS);
            }
            elapsed = System.nanoTime() - begin;
        } finally {
            pool.shutdownNow();
        }

        assertArrayEquals(expected, actual);
        assertEquals("1200", orders.find("A000").order().price());
        var rows = orders.pending(null, expectedRows + 1);
        assertEquals(expectedRows, rows.size());
        for (var row : rows) {
            var order = row.order();
            assertEquals(new Order(order.orderId(), "demo", "SKU42", "테스트", "가상 배송지", "연필", "1200"), order);
        }
        var errors = new AtomicInteger();
        var shipmentJob = new ShipmentSyncJob(orders, shipments::ensure, line -> {
            if (!line.endsWith(" SENT") && !line.endsWith(" SHIPMENT_CONFIRMED")) {
                if (errors.getAndIncrement() == 0) {
                    System.out.println(mode + " " + line.replaceAll("[0-9a-f]{64}", "*"));
                }
            }
        });
        long started = System.nanoTime();
        shipmentJob.run();
        double shipmentSeconds = (System.nanoTime() - started) / 1e9;
        assertEquals(0, errors.get());
        var shipmentRows = mapping(shipments.db(), "SHIPMENT_TB", orders.applicantKey());
        assertEquals(expectedRows, shipmentRows.size());
        assertEquals(mapping(orders.db(), "ORDER_TB", orders.applicantKey()), shipmentRows);
        for (int code : new int[] {201, 200, 409}) {
            var samples = java.util.stream.IntStream.range(0, size)
                    .filter(n -> actual[n] == code)
                    .mapToLong(n -> latency[n])
                    .sorted()
                    .toArray();
            System.out.printf(
                    Locale.ROOT,
                    "%s POST /orders clients=%d code=%d n=%d p95=%.2fms%n",
                    mode,
                    workers,
                    code,
                    samples.length,
                    percentile(samples, 95));
        }
        Arrays.sort(latency);
        System.out.printf(
                Locale.ROOT,
                "%s clients=%d n=%d seconds=%.3f rps=%.1f p50=%.2fms p95=%.2fms p99=%.2fms "
                        + "created=%d replay=%d conflict=%d unexpected=0 shipments=%d shipmentTime=%.3fs%n",
                mode,
                workers,
                size,
                elapsed / 1e9,
                size * 1e9 / elapsed,
                percentile(latency, 50),
                percentile(latency, 95),
                percentile(latency, 99),
                unique,
                size * 3 / 10,
                size / 10,
                expectedRows,
                shipmentSeconds);
    }

    private static String id(String prefix, int n) {
        return String.format(Locale.ROOT, "%s%03d", prefix, n);
    }

    private static double percentile(long[] sorted, int p) {
        return sorted[(int) Math.ceil(p * sorted.length / 100.0) - 1] / 1e6;
    }

    private static HttpRequest request(URI uri, String body, String key) {
        return HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/xml")
                .header("Idempotency-Key", key)
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private int send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray()).statusCode();
    }

    @Test
    @Timeout(45)
    void backlog(@TempDir Path root) throws Exception {
        try (var source = Database.embedded(root.resolve("source"), "orders");
                var target = Database.embedded(root.resolve("target"), "shipments")) {
            var orders = new OrderRepository(source, "load");
            var shipments = new ShipmentRepository(target);
            orders.insertAll(java.util.stream.IntStream.range(0, 401)
                    .mapToObj(n -> OrderTestSupport.sample(id("B", n), 1))
                    .toList());
            var ticks = new AtomicInteger();
            var failures = new AtomicInteger();
            var worker = new ShipmentSyncJob(orders, shipments::ensure, line -> {
                if (!line.endsWith(" SENT") && !line.endsWith(" SHIPMENT_CONFIRMED")) {
                    failures.incrementAndGet();
                }
            });
            var timer = Executors.newSingleThreadScheduledExecutor();
            long start = System.nanoTime();
            try {
                timer.scheduleWithFixedDelay(
                        () -> {
                            ticks.incrementAndGet();
                            worker.run();
                        },
                        0,
                        2,
                        TimeUnit.SECONDS);
                while (!orders.pending(null, 1).isEmpty()) {
                    assertTrue(
                            System.nanoTime() - start < Duration.ofSeconds(30).toNanos());
                    Thread.sleep(20);
                }
                long elapsed = System.nanoTime() - start;
                timer.shutdown();
                assertTrue(timer.awaitTermination(5, TimeUnit.SECONDS));
                assertEquals(0, failures.get());
                assertEquals(
                        401, TestDatabases.scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB WHERE STATUS='SENT'"));
                assertEquals(401, TestDatabases.scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
                assertEquals(mapping(orders.db(), "ORDER_TB", "load"), mapping(shipments.db(), "SHIPMENT_TB", "load"));
                System.out.printf(Locale.ROOT, "backlog=401 ticks=%d drain=%.3fs%n", ticks.get(), elapsed / 1e9);
            } finally {
                timer.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {50, 2000})
    @Timeout(90)
    void sustainedTrafficWithShipmentSync(int periodMillis, @TempDir Path root) throws Exception {
        try (var source = Database.embedded(root.resolve("orders"), "orders");
                var target = Database.embedded(root.resolve("shipments"), "shipments")) {
            var orders = new OrderRepository(source, "load");
            var shipments = new ShipmentRepository(target);
            live(orders, shipments, periodMillis, root, "H2");
        }
    }

    void live(OrderRepository orders, ShipmentRepository shipments, int periodMillis, Path root, String mode)
            throws Exception {
        int workers = 16;
        var failures = new AtomicInteger();
        var shipmentJob = new ShipmentSyncJob(orders, shipments::ensure, message -> {
            if (!message.endsWith(" SENT") && !message.endsWith(" SHIPMENT_CONFIRMED")) {
                failures.incrementAndGet();
            }
        });
        try (var orderService = new OrderService(orders, root.resolve("numbers-" + workers), ignored -> {});
                var api = new OrderController(
                        0,
                        orderService,
                        new ExportService(orders, root.resolve("exports"), (key, csv) -> fail()),
                        ignored -> {})) {
            URI uri = URI.create("http://127.0.0.1:" + api.port() + "/orders");
            String sample = OrderTestSupport.XML;
            var replay = request(uri, sample, "control");
            var conflict = request(uri, sample.replace("1200", "1201"), "control");
            assertEquals(201, send(replay));
            var timer = Executors.newSingleThreadScheduledExecutor();
            var pool = Executors.newFixedThreadPool(workers);
            var sequence = new AtomicInteger();
            var durations = new java.util.ArrayList<Long>();
            try {
                timer.scheduleWithFixedDelay(shipmentJob, 0, periodMillis, TimeUnit.MILLISECONDS);
                var tasks = new java.util.ArrayList<java.util.concurrent.Future<java.util.List<Long>>>();
                long start = System.nanoTime();
                long end = start + Duration.ofSeconds(20).toNanos();
                for (int i = 0; i < workers; i++) {
                    tasks.add(pool.submit(() -> {
                        var times = new java.util.ArrayList<Long>();
                        while (System.nanoTime() < end) {
                            long startedAtNanos = System.nanoTime();
                            int n = sequence.getAndIncrement();
                            assertTrue(n < Order.ID_CAPACITY - 1);
                            var create = request(uri, sample, "new-" + n);
                            for (int index = 0; index < 20; index++) {
                                var input = index == 0 ? create : index == 1 ? conflict : replay;
                                long begin = System.nanoTime();
                                int status = send(input);
                                times.add(System.nanoTime() - begin);
                                assertEquals(index == 0 ? 201 : index == 1 ? 409 : 200, status);
                            }
                            // 클라이언트 16개가 20초 동안 같은 APPLICANT_KEY로 주문번호를 소진하지 않도록 속도를 제한한다.
                            TimeUnit.NANOSECONDS.sleep(startedAtNanos + 16_000_000L - System.nanoTime());
                        }
                        return times;
                    }));
                }
                for (var task : tasks) {
                    durations.addAll(task.get(45, TimeUnit.SECONDS));
                }
                long received = System.nanoTime();
                int queued = orders.db().transaction(c -> {
                    try (var st = c.prepareStatement(
                            "SELECT COUNT(*) FROM ORDER_TB WHERE APPLICANT_KEY=? AND STATUS='PENDING'")) {
                        st.setString(1, orders.applicantKey());
                        try (var rows = st.executeQuery()) {
                            rows.next();
                            return rows.getInt(1);
                        }
                    }
                });
                while (!orders.pending(null, 1).isEmpty()) {
                    assertTrue(
                            System.nanoTime() - received
                                    < Duration.ofSeconds(30).toNanos(),
                            "shipment backlog");
                    Thread.sleep(20);
                }
                long drained = System.nanoTime();
                timer.shutdown();
                assertTrue(timer.awaitTermination(10, TimeUnit.SECONDS));
                assertEquals(0, failures.get());
                assertTrue(sequence.get() > 0);
                assertEquals(sequence.get() * 20, durations.size());
                assertEquals("1200", orders.find("A000").order().price());
                var shipmentRows = mapping(shipments.db(), "SHIPMENT_TB", orders.applicantKey());
                assertEquals(sequence.get() + 1, shipmentRows.size());
                assertEquals(mapping(orders.db(), "ORDER_TB", orders.applicantKey()), shipmentRows);
                var sorted =
                        durations.stream().mapToLong(Long::longValue).sorted().toArray();
                System.out.printf(
                        Locale.ROOT,
                        "%s live interval=%dms clients=%d requests=%d seconds=%.3f rps=%.1f p50=%.2fms p95=%.2fms "
                                + "p99=%.2fms queued=%d drain=%.3fs orders=shipments=%d unexpected=0%n",
                        mode,
                        periodMillis,
                        workers,
                        sorted.length,
                        (received - start) / 1e9,
                        sorted.length * 1e9 / (received - start),
                        percentile(sorted, 50),
                        percentile(sorted, 95),
                        percentile(sorted, 99),
                        queued,
                        (drained - received) / 1e9,
                        sequence.get() + 1);
            } finally {
                timer.shutdownNow();
                pool.shutdownNow();
            }
        }
    }

    private record Key(String applicantKey, String orderId) {}

    private record Shipment(String itemId, String address) {}

    private static java.util.Map<Key, Shipment> mapping(Database db, String table, String applicantKey)
            throws Exception {
        String query = switch (table) {
            case "ORDER_TB" ->
                "SELECT APPLICANT_KEY, ORDER_ID, ITEM_ID, ADDRESS, STATUS FROM ORDER_TB WHERE APPLICANT_KEY=?";
            case "SHIPMENT_TB" ->
                "SELECT APPLICANT_KEY, ORDER_ID, ITEM_ID, ADDRESS, SHIPMENT_ID FROM SHIPMENT_TB WHERE APPLICANT_KEY=?";
            default -> throw new IllegalArgumentException();
        };
        return db.transaction(c -> {
            var result = new java.util.HashMap<Key, Shipment>();
            try (var st = c.prepareStatement(query)) {
                st.setString(1, applicantKey);
                st.setFetchSize(100);
                try (var rs = st.executeQuery()) {
                    while (rs.next()) {
                        assertEquals(applicantKey, rs.getString(1));
                        assertEquals(table.equals("ORDER_TB") ? "SENT" : rs.getString(2), rs.getString(5));
                        var key = new Key(rs.getString(1), rs.getString(2));
                        assertNull(result.put(key, new Shipment(rs.getString(3), rs.getString(4))));
                    }
                }
            }
            return result;
        });
    }
}
