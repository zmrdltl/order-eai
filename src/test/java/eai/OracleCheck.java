package eai;

import static org.junit.jupiter.api.Assertions.*;

import eai.job.ShipmentSyncJob;
import eai.model.Order;
import eai.parser.OrderXmlParser;
import eai.repository.Database;
import eai.repository.OrderRepository;
import eai.repository.ShipmentRepository;
import eai.service.export.ExportService;
import eai.service.export.Upload;
import eai.service.order.OrderService;
import eai.service.order.OrderTestSupport;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// 이 검사는 별도 Oracle 두 곳에 테스트 주문을 남긴다.
class OracleCheck {
    static Main.Stores localOracle() throws SQLException {
        assertEquals("local-oracle", System.getenv("ORDER_EAI_DB"));
        return Main.databases(Main.localSettings());
    }

    @Test
    void roundTrip(@TempDir Path journal) throws Exception {
        assertEquals("disposable", System.getenv("ORDER_EAI_ORACLE_CHECK"), "local test must be explicitly enabled");
        try (var stores = localOracle()) {
            String applicantKey = "qa_" + UUID.randomUUID();
            var orders = new OrderRepository(stores.orders(), applicantKey);
            var shipments = new ShipmentRepository(stores.shipments());
            var input = new Order("A001", "demo", "SKU42", "테스트", "가상 배송지", "연필", "001200");
            var races = OrderTestSupport.race(8, i -> orders.accept(input));
            assertEquals(
                    1,
                    races.stream()
                            .filter(r -> r.result() == Order.Outcome.CREATED)
                            .count());
            assertEquals(
                    7,
                    races.stream()
                            .filter(r -> r.result() == Order.Outcome.REPLAY)
                            .count());
            assertEquals(
                    Order.Outcome.CONFLICT,
                    orders.accept(OrderTestSupport.sample("A001", 42)).result());
            new ShipmentSyncJob(
                            orders,
                            (s, row) -> {
                                shipments.ensure(s, row);
                                throw new SQLException("simulated loss");
                            },
                            ignored -> {})
                    .run();
            assertEquals(OrderRepository.Status.PENDING, orders.find("A001").state());
            assertEquals(1, shipmentCount(stores.shipments(), applicantKey));
            new ShipmentSyncJob(orders, shipments::ensure, ignored -> {}).run();
            assertEquals(OrderRepository.Status.SENT, orders.find("A001").state());
            assertEquals(1, shipmentCount(stores.shipments(), applicantKey));
            var exports = new ExportService(orders, journal, (id, bytes) -> {
                assertEquals(
                        "report_id,order_id,item_id,price\r\n" + id + ",A001,SKU42,001200\r\n",
                        new String(bytes, StandardCharsets.UTF_8));
                return Upload.Outcome.SENT;
            });
            assertTrue(exports.request("one").created());
            assertFalse(exports.request("one").created());
        }
    }

    @Test
    void shipmentSyncLocksOnlyTheCurrentOrderUntilStatusCommit() throws Exception {
        assertEquals("disposable", System.getenv("ORDER_EAI_ORACLE_CHECK"));
        try (var stores = localOracle()) {
            var orders = new OrderRepository(stores.orders(), "lock_" + UUID.randomUUID());
            var shipments = new ShipmentRepository(stores.shipments());
            orders.accept(OrderTestSupport.sample("A001", 1));
            orders.accept(OrderTestSupport.sample("A002", 2));
            var worker = new ShipmentSyncJob(
                    orders,
                    (key, row) -> {
                        String id = row.order().orderId();
                        var busy = assertThrows(SQLException.class, () -> lockOrder(orders, id));
                        assertEquals(54, busy.getErrorCode());
                        return shipments.ensure(key, row);
                    },
                    ignored -> {});
            orders.db().transaction(c -> {
                try (var st = c.prepareStatement(
                        "UPDATE ORDER_TB SET ADDRESS='updated' WHERE APPLICANT_KEY=? AND ORDER_ID='A001'")) {
                    st.setString(1, orders.applicantKey());
                    assertEquals(1, st.executeUpdate());
                }
                worker.run();
                assertEquals(OrderRepository.Status.PENDING, orders.find("A001").state());
                assertEquals(OrderRepository.Status.SENT, orders.find("A002").state());
                assertEquals(1, shipmentCount(stores.shipments(), orders.applicantKey()));
                return null;
            });
            worker.run();
            assertEquals(OrderRepository.Status.SENT, orders.find("A001").state());
            assertEquals(2, shipmentCount(stores.shipments(), orders.applicantKey()));
            assertTrue(shipments.ensure(orders.applicantKey(), orders.find("A001")));
        }
    }

    private static void lockOrder(OrderRepository orders, String id) throws SQLException {
        orders.db().transaction(c -> {
            try (var st = c.prepareStatement(
                    "SELECT ORDER_ID FROM ORDER_TB WHERE APPLICANT_KEY=? AND ORDER_ID=? FOR UPDATE NOWAIT")) {
                st.setString(1, orders.applicantKey());
                st.setString(2, id);
                try (var rs = st.executeQuery()) {
                    assertTrue(rs.next());
                }
            }
            return null;
        });
    }

    @Test
    void rejectedAddressDoesNotConsumeAnOrderNumber(@TempDir Path root) throws Exception {
        assertEquals("disposable", System.getenv("ORDER_EAI_ORACLE_CHECK"));
        try (var stores = localOracle()) {
            var orders = new OrderRepository(stores.orders(), "length_" + UUID.randomUUID());
            var xml = new OrderXmlParser();
            var invalid = xml.parse(
                    OrderTestSupport.XML.replace("가상 배송지", "가".repeat(34)).getBytes(StandardCharsets.UTF_8), null);
            var valid = xml.parse(OrderTestSupport.XML.getBytes(StandardCharsets.UTF_8), null);
            try (var orderService = new OrderService(orders, root, ignored -> {})) {
                var failed =
                        orderService.accept(invalid, "first", "trace").rows().get(0);
                assertEquals(Order.Outcome.FIELD_TOO_LONG, failed.status());
                assertNull(failed.orderId());
                assertNull(orders.find("A000"));
            }
            try (var orderService = new OrderService(orders, root, ignored -> {})) {
                var accepted =
                        orderService.accept(valid, "second", "trace").rows().get(0);
                assertEquals(Order.Outcome.CREATED, accepted.status());
                assertEquals("A000", accepted.orderId());
                assertEquals(
                        "A001",
                        orderService
                                .accept(valid, "first", "trace")
                                .rows()
                                .get(0)
                                .orderId());
            }
        }
    }

    @Test
    void byteLimitAndIncompleteOrder() throws Exception {
        assertEquals("disposable", System.getenv("ORDER_EAI_ORACLE_CHECK"));
        try (var stores = localOracle()) {
            var key = "check_" + UUID.randomUUID();
            var orders = new OrderRepository(stores.orders(), key);
            var shipments = new ShipmentRepository(stores.shipments());
            var incomplete = new Order("A001", null, null, null, null, null, null);
            assertEquals(Order.Outcome.CREATED, orders.accept(incomplete).result());
            new ShipmentSyncJob(orders, shipments::ensure, ignored -> {}).run();
            assertEquals(OrderRepository.Status.BLOCKED, orders.find("A001").state());
            assertEquals(0, shipmentCount(stores.shipments(), key));
            var shortOrder = new Order("B001", "U", "I", "이름", "가".repeat(33), "상품", "1");
            assertEquals(Order.Outcome.CREATED, orders.accept(shortOrder).result());
            var longOrder = new Order("B002", "U", "I", "이름", "가".repeat(34), "상품", "1");
            var accepted = orders.accept(longOrder);
            // 로컬 검증 DB는 AL32UTF8, BYTE 환경이다. 한글 34자는 102바이트다.
            assertEquals(Order.Outcome.FIELD_TOO_LONG, accepted.result());
            assertNull(orders.find(longOrder.orderId()));
            assertEquals(Order.Outcome.REPLAY, orders.accept(shortOrder).result());
        }
    }

    private int shipmentCount(Database db, String applicantKey) throws SQLException {
        return db.transaction(c -> {
            try (var query = c.prepareStatement("SELECT COUNT(*) FROM SHIPMENT_TB WHERE APPLICANT_KEY=?")) {
                query.setString(1, applicantKey);
                try (var rows = query.executeQuery()) {
                    rows.next();
                    return rows.getInt(1);
                }
            }
        });
    }
}
