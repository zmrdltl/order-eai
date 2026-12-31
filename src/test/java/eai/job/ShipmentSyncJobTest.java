package eai.job;

import static eai.model.Order.Outcome.*;
import static eai.repository.TestDatabases.scalar;
import static org.junit.jupiter.api.Assertions.*;

import eai.model.Order;
import eai.repository.OrderRepository;
import eai.repository.ShipmentRepository;
import eai.repository.TestDatabases;
import eai.service.order.OrderTestSupport;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ShipmentSyncJobTest extends OrderTestSupport {
    ShipmentRepository shipments;

    @BeforeEach
    void destination() throws Exception {
        shipments = new ShipmentRepository(TestDatabases.memory("shipments"));
    }

    @AfterEach
    void closeShipments() throws SQLException {
        if (shipments != null) {
            shipments.db().close();
        }
    }

    @Test
    void shipmentIdentityIsIndependentOfOrderId() throws Exception {
        Order order = sample("K010", 1200);
        String key = orders.applicantKey();
        assertTrue(shipments.ensure(key, "S001", order));
        assertTrue(shipments.ensure(key, "S001", order));
        assertTrue(shipments.ensure(key, "S002", order));
        assertFalse(shipments.ensure(key, "S001", sample("K011", 1200)));
        assertFalse(shipments.ensure(key, "S001", new Order("K010", null, "SKU42", null, "different", null, null)));
        assertFalse(shipments.ensure(key, "S001", new Order("K010", null, "other", null, order.address(), null, null)));
        assertEquals(2, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB WHERE ORDER_ID='K010'"));
        assertThrows(IllegalArgumentException.class, () -> shipments.ensure(key, "SS001", order));
    }

    @Test
    void shipmentSyncUsesCurrentAddressAndSkipsOrdersPutOnHoldAfterScan() throws Exception {
        for (String id : List.of("A001", "A002", "A003")) {
            orders.accept(sample(id, 1));
        }
        new ShipmentSyncJob(
                        orders,
                        (key, row) -> {
                            if ("A001".equals(row.order().orderId())) {
                                orders.db().transaction(c -> {
                                    update(c, "UPDATE ORDER_TB SET ADDRESS='changed' WHERE ORDER_ID='A002'");
                                    return update(c, "UPDATE ORDER_TB SET STATUS='BLOCKED' WHERE ORDER_ID='A003'");
                                });
                            }
                            return shipments.ensure(key, row);
                        },
                        ignored -> {})
                .run();
        assertEquals(
                1,
                scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB WHERE ADDRESS='changed' AND ORDER_ID='A002'"));
        assertEquals(OrderRepository.Status.SENT, orders.find("A002").state());
        assertEquals(0, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB WHERE ORDER_ID='A003'"));
        assertEquals(OrderRepository.Status.BLOCKED, orders.find("A003").state());
    }

    @Test
    void skipLockedOrderAndRevisitAfterRelease() throws Exception {
        orders.accept(sample("A001", 1));
        orders.accept(sample("A002", 1));
        var worker = new ShipmentSyncJob(orders, shipments::ensure, ignored -> {});
        orders.db().transaction(c -> {
            update(c, "UPDATE ORDER_TB SET ADDRESS='new' WHERE ORDER_ID='A001'");
            worker.run();
            assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
            assertEquals(OrderRepository.Status.SENT, orders.find("A002").state());
            return null;
        });
        worker.run();
        assertEquals(2, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB WHERE ADDRESS='new'"));
    }

    @Test
    void changedAddressPreventsStaleAcknowledgement() throws Exception {
        orders.accept(sample("A001", 10));
        var stale = orders.find("A001");
        assertTrue(shipments.ensure(orders.applicantKey(), stale));
        orders.db().transaction(c -> update(c, "UPDATE ORDER_TB SET ADDRESS='changed'"));
        new ShipmentSyncJob(orders, shipments::ensure, ignored -> {}).run();
        assertEquals(OrderRepository.Status.BLOCKED, orders.find("A001").state());
        assertEquals(0, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB WHERE ADDRESS='changed'"));
    }

    @Test
    void isolatesApplicantsInBothDatabases() throws Exception {
        var other = new OrderRepository(orders.db(), "other");
        orders.accept(sample("A001", 1));
        assertNull(other.find("A001"));
        assertEquals(CREATED, other.accept(sample("A001", 2)).result());
        for (var source : List.of(orders, other)) {
            new ShipmentSyncJob(source, shipments::ensure, s -> {}).run();
            assertEquals(OrderRepository.Status.SENT, source.find("A001").state());
        }
        assertEquals(2, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
    }

    @Test
    void crashAfterShipmentCommitAndBeforeOrderUpdate() throws Exception {
        orders.accept(sample("A001", 1));
        var trace = new ArrayList<String>();
        new ShipmentSyncJob(
                        orders,
                        (applicantKey, row) -> {
                            shipments.ensure(applicantKey, row);
                            throw new SQLException("lost acknowledgement");
                        },
                        trace::add)
                .run();
        assertEquals(OrderRepository.Status.PENDING, orders.find("A001").state());
        String prefix = "shipment " + orders.find("A001").receipt() + " ";
        assertTrue(trace.get(0).startsWith(prefix + "SHIPMENT_WRITE "));
        assertTrue(trace.get(0).endsWith("RETRY"));
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        new ShipmentSyncJob(orders, shipments::ensure, trace::add).run();
        assertTrue(trace.stream().anyMatch(s -> s.startsWith(prefix) && s.contains("반영") && s.endsWith(" SENT")));
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        assertEquals(OrderRepository.Status.SENT, orders.find("A001").state());
        assertEquals(REPLAY, orders.accept(sample("A001", 1)).result());
        assertEquals(OrderRepository.Status.SENT, orders.find("A001").state());
    }

    @Test
    void incompleteShipmentsAreHeldBeforeInsert() throws Exception {
        var audit = new ArrayList<String>();
        orders.accept(new Order("A001", null, null, null, "street", null, "1"));
        orders.accept(new Order("A002", null, "I1", null, " ", null, "2"));
        orders.accept(sample("A003", 3));
        new ShipmentSyncJob(orders, shipments::ensure, audit::add).run();
        assertEquals(OrderRepository.Status.BLOCKED, orders.find("A001").state());
        assertEquals(OrderRepository.Status.BLOCKED, orders.find("A002").state());
        assertEquals(OrderRepository.Status.SENT, orders.find("A003").state());
        assertTrue(audit.stream().anyMatch(s -> s.endsWith("ITEM_MISSING")));
        assertTrue(audit.stream().anyMatch(s -> s.endsWith("ADDRESS_MISSING")));
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
    }

    @Test
    void identifyTheFailedStepWithoutLoggingOrderData() throws Exception {
        orders.accept(sample("A001", 1));
        var audit = new ArrayList<String>();
        new ShipmentSyncJob(
                        orders,
                        (key, row) -> {
                            throw new SQLException("customer address", "08000", 12516);
                        },
                        audit::add)
                .run();
        assertTrue(audit.get(0).contains("SHIPMENT_WRITE"));
        assertFalse(audit.get(0).contains("customer address"));
        audit.clear();
        orders.db()
                .transaction(
                        c -> update(c, "ALTER TABLE ORDER_TB ADD CONSTRAINT keep_pending CHECK (STATUS='PENDING')"));
        var worker = new ShipmentSyncJob(orders, shipments::ensure, audit::add);
        worker.run();
        assertTrue(audit.stream().anyMatch(s -> s.contains("ORDER_STATUS") && s.endsWith(" RETRY")));
        assertEquals(OrderRepository.Status.PENDING, orders.find("A001").state());
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        orders.db().transaction(c -> update(c, "ALTER TABLE ORDER_TB DROP CONSTRAINT keep_pending"));
        worker.run();
        assertEquals(OrderRepository.Status.SENT, orders.find("A001").state());
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
    }

    @Test
    void competingShipmentJobsShareOneDestinationRecord() throws Exception {
        orders.accept(sample("A001", 1));
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var worker = new ShipmentSyncJob(
                orders,
                (key, row) -> {
                    attempts.incrementAndGet();
                    return shipments.ensure(key, row);
                },
                ignored -> {});
        race(16, i -> {
            worker.run();
            return i;
        });
        assertEquals(1, attempts.get());
        assertEquals(1, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        assertEquals(OrderRepository.Status.SENT, orders.find("A001").state());
    }

    @Test
    void conflictingShipmentIsHeldAndOtherOrdersAdvance() throws Exception {
        orders.accept(sample("A001", 1));
        orders.accept(sample("A002", 1));
        shipments.ensure(orders.applicantKey(), "A001", sample("Z999", 1));
        new ShipmentSyncJob(orders, shipments::ensure, s -> {}).run();
        assertEquals(OrderRepository.Status.BLOCKED, orders.find("A001").state());
        assertEquals(OrderRepository.Status.SENT, orders.find("A002").state());
        assertEquals(2, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
    }

    @Test
    void pageOfFailuresDoesNotStarveLaterOrders() throws Exception {
        for (int i = 0; i <= 100; i++) {
            orders.accept(sample("A%03d".formatted(i), 1));
        }
        var worker = new ShipmentSyncJob(
                orders,
                (applicantKey, row) -> {
                    if (!row.order().orderId().equals("A100")) {
                        throw new SQLException();
                    }
                    return shipments.ensure(applicantKey, row);
                },
                s -> {});
        worker.run();
        assertEquals(OrderRepository.Status.SENT, orders.find("A100").state());
        assertEquals(100, orders.pending(null, 101).size());
    }

    @Test
    void snapshotEndsBeforeNewHighKeysAndRevisitsEarlierOnes() throws Exception {
        for (int i = 0; i < 101; i++) {
            orders.accept(sample("B%03d".formatted(i), 1));
        }
        var worker = new ShipmentSyncJob(
                orders,
                (applicantKey, row) -> {
                    if (row.order().orderId().equals("B000")) {
                        orders.accept(sample("A001", 2));
                        orders.accept(sample("C001", 3));
                    }
                    return shipments.ensure(applicantKey, row);
                },
                s -> {});
        worker.run();
        assertEquals(101, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        assertEquals(OrderRepository.Status.PENDING, orders.find("A001").state());
        assertEquals(OrderRepository.Status.PENDING, orders.find("C001").state());
        worker.run();
        assertEquals(103, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
        assertTrue(orders.pending(null, 1).isEmpty());
    }

    @Test
    void connectionOutageStopsThePassAndDoesNotBlockNewOrders() throws Exception {
        for (int i = 0; i < 120; i++) {
            orders.accept(sample("B%03d".formatted(i), 1));
        }
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var worker = new ShipmentSyncJob(
                orders,
                (applicantKey, row) -> {
                    attempts.incrementAndGet();
                    entered.countDown();
                    try {
                        if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new AssertionError("timeout");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    throw new SQLException("pool", new java.sql.SQLRecoverableException("test outage"));
                },
                s -> {});
        var task = new java.util.concurrent.FutureTask<Void>(worker, null);
        var thread = new Thread(task);
        thread.start();
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(CREATED, orders.accept(sample("C001", 1)).result());
        } finally {
            release.countDown();
            thread.join(5000);
        }
        task.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(1, attempts.get());
        assertEquals(121, orders.pending(null, 122).size());
        new ShipmentSyncJob(orders, shipments::ensure, s -> {}).run();
        assertTrue(orders.pending(null, 1).isEmpty());
        assertEquals(121, scalar(shipments.db(), "SELECT COUNT(*) FROM SHIPMENT_TB"));
    }
}
