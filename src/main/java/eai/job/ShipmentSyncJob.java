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
            audit.accept("shipment SCAN_FAILED " + cause(failure) + " 대기 주문을 읽지 못했습니다. 다음 주기에 다시 확인합니다.");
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
                    String message = state == OrderRepository.Status.SENT
                            ? "배송 DB 반영과 주문 상태 갱신을 마쳤습니다."
                            : "배송을 보류했습니다. 같은 접수번호의 사유를 확인하세요.";
                    audit.accept(trace + message + " " + state);
                }
                return true;
            } catch (SQLException | RuntimeException failure) {
                String action = switch (stage) {
                    case "ORDER_READ" -> "주문 조회";
                    case "SHIPMENT_WRITE" -> "배송 저장";
                    default -> "주문 상태 갱신";
                };
                audit.accept(
                        trace + stage + " " + cause(failure) + " " + action + " 중 오류가 발생했습니다. 다음 주기에 다시 확인합니다. RETRY");
                return !connectionFailure(failure);
            }
        }

        private OrderRepository.Status syncShipment(OrderRepository.Stored row) throws SQLException {
            stage = "SHIPMENT_WRITE";
            Order order = row.order();
            String reason;
            if (order.itemId() == null || order.itemId().isBlank()) {
                reason = "상품번호가 없습니다. ITEM_MISSING";
            } else if (order.address() == null || order.address().isBlank()) {
                reason = "주소가 없습니다. ADDRESS_MISSING";
            } else if (!Order.ID.matcher(order.orderId()).matches()) {
                reason = "주문번호 형식이 올바르지 않습니다. INVALID_ORDER_ID";
            } else if (!destination.ensure(orders.applicantKey(), row)) {
                reason = "기존 배송 기록과 주문 정보가 다릅니다. SHIPMENT_CONFLICT";
            } else {
                reason = null;
            }

            audit.accept(trace + (reason == null ? "배송 DB에서 주문과 일치하는 기록을 확인했습니다. SHIPMENT_CONFIRMED" : reason));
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
