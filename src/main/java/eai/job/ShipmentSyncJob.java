package eai.job;

import eai.model.Order;
import eai.repository.Database;
import eai.repository.OrderRepository;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.function.Consumer;

public final class ShipmentSyncJob implements Runnable {
    public interface Destination {
        boolean ensure(String applicantKey, OrderRepository.Stored row) throws SQLException;
    }

    private static final int PAGE_SIZE = 100;
    private final OrderRepository orders;
    private final Destination destination;
    private final Consumer<String> audit;

    public ShipmentSyncJob(OrderRepository orders, Destination destination, Consumer<String> audit) {
        this.orders = orders;
        this.destination = destination;
        this.audit = audit;
    }

    @Override
    public void run() {
        try {
            // 새 주문이 계속 들어와도 다음 순회에서 실패한 주문을 다시 처리한다.
            String through = orders.lastPendingId();
            if (through == null) {
                return;
            }
            String after = null;
            while (!Thread.currentThread().isInterrupted()) {
                var page = orders.pending(after, through, PAGE_SIZE);
                for (var row : page) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    var attempt = new Attempt(row.receipt());
                    after = row.order().orderId();
                    if (!attempt.sync(after)) {
                        return;
                    }
                }
                if (page.size() < PAGE_SIZE || through.equals(after)) {
                    return;
                }
            }
        } catch (SQLException | RuntimeException failure) {
            audit.accept("shipment SCAN_FAILED " + cause(failure));
        }
    }

    private static String cause(Exception failure) {
        return failure instanceof SQLException sql
                ? Database.errorCode(sql)
                : failure.getClass().getSimpleName();
    }

    private final class Attempt {
        private final String trace;
        private String stage = "ORDER_READ";

        Attempt(String receipt) {
            trace = "shipment " + receipt + " ";
        }

        boolean sync(String id) {
            try {
                var state = orders.processPending(id, this::syncShipment);
                if (state != null) {
                    audit.accept(trace + state);
                }
                return true;
            } catch (SQLException | RuntimeException failure) {
                audit.accept(trace + stage + " " + cause(failure) + " RETRY");
                return !connectionFailure(failure);
            }
        }

        private OrderRepository.Status syncShipment(OrderRepository.Stored row) throws SQLException {
            stage = "SHIPMENT_WRITE";
            Order order = row.order();
            String reason;
            if (order.itemId() == null || order.itemId().isBlank()) {
                reason = "ITEM_MISSING";
            } else if (order.address() == null || order.address().isBlank()) {
                reason = "ADDRESS_MISSING";
            } else if (!Order.ID.matcher(order.orderId()).matches()) {
                reason = "INVALID_ORDER_ID";
            } else if (!destination.ensure(orders.applicantKey(), row)) {
                reason = "SHIPMENT_CONFLICT";
            } else {
                reason = null;
            }

            audit.accept(trace + (reason == null ? "SHIPMENT_CONFIRMED" : reason));
            stage = "ORDER_STATUS";
            return reason == null ? OrderRepository.Status.SENT : OrderRepository.Status.BLOCKED;
        }
    }

    private static boolean connectionFailure(Throwable failure) {
        if (!(failure instanceof SQLException sql)) {
            return false;
        }
        // SQLException 반복자는 연결 풀에서 감싼 원인과 다음 SQL 예외도 돌려준다.
        for (Throwable error : sql) {
            if (error instanceof SQLTransientConnectionException
                    || error instanceof SQLNonTransientConnectionException
                    || error instanceof SQLRecoverableException) {
                return true;
            }
            if (error instanceof SQLException cause
                    && (cause.getErrorCode() == 12516
                            || cause.getSQLState() != null
                                    && cause.getSQLState().startsWith("08"))) {
                return true;
            }
        }
        return false;
    }
}
