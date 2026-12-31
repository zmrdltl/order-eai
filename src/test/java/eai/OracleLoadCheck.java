package eai;

import static org.junit.jupiter.api.Assertions.*;

import eai.controller.OrderController;
import eai.repository.Database;
import eai.repository.OrderRepository;
import eai.repository.ShipmentRepository;
import eai.repository.TestDatabases;
import eai.service.export.ExportService;
import eai.service.order.OrderService;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class OracleLoadCheck {
    private static Database direct(String side) throws Exception {
        String prefix = "ORDER_EAI_" + side + "_";
        return TestDatabases.directOracle(
                Integer.parseInt(System.getenv(prefix + "PORT")),
                System.getenv(prefix + "SERVICE"),
                System.getenv(prefix + "USER"),
                System.getenv(prefix + "PASSWORD"));
    }

    @TempDir
    Path root;

    private final LoadCheck load = new LoadCheck();

    @Test
    @Timeout(600)
    void compare() throws Exception {
        assertEquals("disposable", System.getenv("ORDER_EAI_ORACLE_CHECK"));
        try (var db = OracleCheck.localOracle()) {
            for (int round = 1; round <= 3; round++) {
                for (int clients : new int[] {1, 8, 32}) {
                    run(db, clients, 360, "pool round=" + round);
                }
            }
            for (int round = 1; round <= 3; round++) {
                run(db, 8, 1200, "pool round=" + round);
            }
            var orders = new OrderRepository(db.orders(), "run_" + UUID.randomUUID());
            load.live(orders, new ShipmentRepository(db.shipments()), 2000, root, "ORACLE_BENCH");
        }
    }

    @Test
    @Timeout(180)
    void single() throws Exception {
        assertEquals("disposable", System.getenv("ORDER_EAI_ORACLE_CHECK"));
        try (var pooled = OracleCheck.localOracle();
                var direct = new Main.Stores(direct("ORDERS"), direct("SHIPMENTS"))) {
            run(direct, 1, 50, "direct");
            run(pooled, 1, 50, "pool");
        }
    }

    private void run(Main.Stores db, int clients, int requests, String mode) throws Exception {
        var orders = new OrderRepository(db.orders(), "bench_" + UUID.randomUUID());
        var exports = new ExportService(orders, root, (id, csv) -> fail());
        var errors = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        java.util.function.Consumer<String> audit = message -> {
            int offset = message.indexOf(" code=");
            if (offset > 0 && errors.add(message.substring(offset))) {
                System.out.println("ORACLE_BENCH" + message.substring(offset));
            }
        };
        try (var orderService = new OrderService(orders, root.resolve("numbers"), audit);
                var api = new OrderController(0, orderService, exports, audit)) {
            load.measureStage(
                    api, clients, orders, new ShipmentRepository(db.shipments()), requests, "ORACLE_BENCH " + mode);
        }
    }
}
