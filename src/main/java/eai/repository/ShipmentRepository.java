package eai.repository;

import eai.model.Order;
import java.sql.SQLException;
import java.util.Objects;

public record ShipmentRepository(Database db) {
    public boolean ensure(String applicantKey, OrderRepository.Stored row) throws SQLException {
        // 한 주문에 한 배송을 만드는 앱 규칙이다. 재시도할 때도 같은 배송번호를 쓴다.
        Order order = row.order();
        return ensure(applicantKey, order.orderId(), order);
    }

    public boolean ensure(String applicantKey, String shipmentId, Order order) throws SQLException {
        if (!Order.ID.matcher(shipmentId).matches()) {
            throw new IllegalArgumentException();
        }
        try {
            return db.transaction(c -> {
                try (var st = c.prepareStatement("""
                        INSERT INTO SHIPMENT_TB (SHIPMENT_ID, APPLICANT_KEY, ORDER_ID, ITEM_ID, ADDRESS)
                        VALUES (?, ?, ?, ?, ?)
                        """)) {
                    st.setString(1, shipmentId);
                    st.setString(2, applicantKey);
                    st.setString(3, order.orderId());
                    st.setString(4, order.itemId());
                    st.setString(5, order.address());
                    st.executeUpdate();
                    return true;
                }
            });
        } catch (SQLException failure) {
            if (!Database.duplicate(failure)) {
                throw failure;
            }
            return db.transaction(c -> {
                try (var st = c.prepareStatement("""
                        SELECT ORDER_ID, ITEM_ID, ADDRESS FROM SHIPMENT_TB
                        WHERE SHIPMENT_ID=? AND APPLICANT_KEY=?
                        """)) {
                    st.setString(1, shipmentId);
                    st.setString(2, applicantKey);
                    try (var rs = st.executeQuery()) {
                        if (!rs.next()) {
                            throw failure;
                        }
                        return order.orderId().equals(rs.getString(1))
                                && Objects.equals(order.itemId(), rs.getString(2))
                                && Objects.equals(order.address(), rs.getString(3));
                    }
                }
            });
        }
    }
}
