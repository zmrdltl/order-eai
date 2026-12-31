package eai.repository;

import eai.model.Order;
import eai.model.Receipt;
import java.io.Serial;
import java.sql.BatchUpdateException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public record OrderRepository(Database db, String applicantKey) {
    public enum Status {
        PENDING,
        SENT,
        BLOCKED,
        UNKNOWN;

        static Status read(String value) {
            if (value != null) {
                for (Status state : values()) {
                    if (state.name().equals(value)) {
                        return state;
                    }
                }
            }
            return UNKNOWN;
        }
    }

    public static final class ReplayLookupFailed extends SQLException {
        @Serial
        private static final long serialVersionUID = 1L;

        ReplayLookupFailed(SQLException cause) {
            super("replay lookup", cause.getSQLState(), cause.getErrorCode(), cause);
        }
    }

    public record Acceptance(Order.Outcome result, String receipt) {}

    public record Stored(Order order, String receipt, Status state) {
        public Acceptance compare(Order incoming) {
            return new Acceptance(order.equals(incoming) ? Order.Outcome.REPLAY : Order.Outcome.CONFLICT, receipt);
        }
    }

    public OrderRepository {
        Order.checkText(applicantKey);
    }

    // 이미 배정된 번호는 재전송일 가능성이 높다. 먼저 조회해 불필요한 INSERT 실패를 피한다.
    public Acceptance accept(Order order) throws SQLException {
        var prior = lookup(order.orderId());
        if (prior == null) {
            try {
                return insert(order);
            } catch (SQLException failure) {
                if (!Database.duplicate(failure)) {
                    throw failure;
                }
                prior = lookup(order.orderId());
                if (prior == null) {
                    throw new ReplayLookupFailed(failure);
                }
            }
        }
        return prior.compare(order);
    }

    public Stored lookup(String id) throws ReplayLookupFailed {
        try {
            return find(id);
        } catch (SQLException failure) {
            throw new ReplayLookupFailed(failure);
        }
    }

    private static final int LOOKUP_SIZE = 100;
    private static final String FIND_ORDERS =
            "SELECT * FROM ORDER_TB WHERE APPLICANT_KEY=? AND ORDER_ID IN (" + "?,".repeat(LOOKUP_SIZE - 1) + "?)";

    // 여러 상품을 재전송해도 상품마다 연결을 새로 빌리지 않는다.
    public Map<String, Stored> lookupAll(List<String> ids) throws ReplayLookupFailed {
        if (ids.isEmpty()) {
            return Map.of();
        }
        if (ids.size() == 1) {
            var id = ids.get(0);
            var row = lookup(id);
            return row == null ? Map.of() : Map.of(id, row);
        }
        try {
            return db.transaction(c -> {
                var result = new HashMap<String, Stored>();
                try (var st = c.prepareStatement(FIND_ORDERS)) {
                    st.setString(1, applicantKey);
                    st.setFetchSize(LOOKUP_SIZE);
                    for (int offset = 0; offset < ids.size(); offset += LOOKUP_SIZE) {
                        int count = Math.min(LOOKUP_SIZE, ids.size() - offset);
                        for (int i = 0; i < LOOKUP_SIZE; i++) {
                            st.setString(i + 2, i < count ? ids.get(offset + i) : null);
                        }
                        try (var rows = st.executeQuery()) {
                            while (rows.next()) {
                                var stored = read(rows);
                                result.put(stored.order().orderId(), stored);
                            }
                        }
                    }
                }
                return result;
            });
        } catch (SQLException failure) {
            throw new ReplayLookupFailed(failure);
        }
    }

    private static final String INSERT = """
            INSERT INTO ORDER_TB
            (ORDER_ID, APPLICANT_KEY, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE, STATUS)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    // SQL 실행 실패와 커밋 결과를 알 수 없는 연결 장애를 구분한다.
    public static final class InsertFailed extends SQLException {
        @Serial
        private static final long serialVersionUID = 1L;

        private final int position;

        InsertFailed(SQLException cause, int position) {
            super("order insert", cause.getSQLState(), cause.getErrorCode(), cause);
            this.position = position;
        }

        public int position() {
            return position;
        }

        public boolean tooLong() {
            return getErrorCode() == 12899;
        }
    }

    public Acceptance insert(Order order) throws SQLException {
        String receipt = Receipt.of("order", applicantKey, order.orderId());
        try {
            insertAll(List.of(order));
            return new Acceptance(Order.Outcome.CREATED, receipt);
        } catch (InsertFailed failure) {
            if (failure.tooLong()) {
                return new Acceptance(Order.Outcome.FIELD_TOO_LONG, receipt);
            }
            throw failure;
        }
    }

    public void insertAll(List<Order> orders) throws SQLException {
        if (orders.isEmpty()) {
            return;
        }
        db.transaction(c -> {
            try (var st = c.prepareStatement(INSERT)) {
                for (int i = 0; i < orders.size(); i++) {
                    try {
                        bind(st, orders.get(i));
                        if (orders.size() == 1) {
                            st.executeUpdate();
                        } else {
                            st.addBatch();
                        }
                    } catch (SQLException failure) {
                        throw new InsertFailed(failure, i);
                    }
                }
                if (orders.size() > 1) {
                    executeBatch(st, orders.size());
                }
            }
            return null;
        });
    }

    private void bind(PreparedStatement st, Order order) throws SQLException {
        st.setString(1, order.orderId());
        st.setString(2, applicantKey);
        st.setString(3, order.userId());
        st.setString(4, order.itemId());
        st.setString(5, order.name());
        st.setString(6, order.address());
        st.setString(7, order.itemName());
        st.setString(8, order.price());
        st.setString(9, order.address() == null ? Status.BLOCKED.name() : Status.PENDING.name());
    }

    private static void executeBatch(PreparedStatement st, int size) throws SQLException {
        int[] counts;
        try {
            counts = st.executeBatch();
        } catch (BatchUpdateException failure) {
            // 일부 드라이버는 실패한 행 전까지만, 일부는 전체 실행 결과를 보낸다.
            int[] updates = failure.getUpdateCounts();
            int position = -1;
            if (updates != null && updates.length < size) {
                position = updates.length;
            } else if (updates != null && updates.length == size) {
                for (int i = 0; i < size; i++) {
                    if (updates[i] == Statement.EXECUTE_FAILED) {
                        if (position >= 0) {
                            position = -1;
                            break;
                        }
                        position = i;
                    }
                }
            }
            throw new InsertFailed(failure, position);
        } catch (SQLException failure) {
            throw new InsertFailed(failure, -1);
        }
        if (counts.length != size) {
            throw new InsertFailed(new SQLException("incomplete batch"), -1);
        }
        for (int i = 0; i < size; i++) {
            if (counts[i] != 1 && counts[i] != Statement.SUCCESS_NO_INFO) {
                throw new InsertFailed(new SQLException("unexpected insert count"), i);
            }
        }
    }

    public Status findStatus(String id) throws SQLException {
        return db.query(c -> {
            try (var st = c.prepareStatement("SELECT STATUS FROM ORDER_TB WHERE APPLICANT_KEY=? AND ORDER_ID=?")) {
                st.setString(1, applicantKey);
                st.setString(2, id);
                try (var rs = st.executeQuery()) {
                    return rs.next() ? Status.read(rs.getString(1)) : null;
                }
            }
        });
    }

    public Stored find(String id) throws SQLException {
        return db.query(c -> {
            try (var st = c.prepareStatement("SELECT * FROM ORDER_TB WHERE APPLICANT_KEY=? AND ORDER_ID=?")) {
                st.setString(1, applicantKey);
                st.setString(2, id);
                try (var rs = st.executeQuery()) {
                    return rs.next() ? read(rs) : null;
                }
            }
        });
    }

    public void forEachNumber(java.util.function.Consumer<String> consumer) throws SQLException {
        scan("SELECT ORDER_ID FROM ORDER_TB WHERE APPLICANT_KEY=?", row -> consumer.accept(row.getString(1)));
    }

    @FunctionalInterface
    public interface ReportConsumer {
        void accept(String orderId, String itemId, String price) throws SQLException;
    }

    public void forEachReportRow(ReportConsumer consumer) throws SQLException {
        scan("""
                SELECT ORDER_ID, ITEM_ID, PRICE FROM ORDER_TB WHERE APPLICANT_KEY=? ORDER BY ORDER_ID
                """, row -> consumer.accept(row.getString(1), row.getString(2), row.getString(3)));
    }

    @FunctionalInterface
    private interface RowReader {
        void read(ResultSet row) throws SQLException;
    }

    private void scan(String sql, RowReader reader) throws SQLException {
        db.query(c -> {
            try (var st = c.prepareStatement(sql)) {
                st.setString(1, applicantKey);
                st.setFetchSize(512);
                try (var rows = st.executeQuery()) {
                    while (rows.next()) {
                        reader.read(rows);
                    }
                }
            }
            return null;
        });
    }

    public String lastPendingId() throws SQLException {
        return db.query(c -> {
            try (var st = c.prepareStatement("""
                    SELECT MAX(ORDER_ID) FROM ORDER_TB WHERE APPLICANT_KEY=? AND STATUS='PENDING'
                    """)) {
                st.setString(1, applicantKey);
                try (var rs = st.executeQuery()) {
                    rs.next();
                    return rs.getString(1);
                }
            }
        });
    }

    public List<Stored> pending(String after, int limit) throws SQLException {
        return pending(after, null, limit);
    }

    public List<Stored> pending(String after, String through, int limit) throws SQLException {
        return db.query(c -> {
            var rows = new ArrayList<Stored>();
            String sql = "SELECT * FROM ORDER_TB WHERE APPLICANT_KEY=? AND STATUS='PENDING'"
                    + (after == null ? "" : " AND ORDER_ID>?")
                    + (through == null ? "" : " AND ORDER_ID<=?") + " ORDER BY ORDER_ID";
            try (var st = c.prepareStatement(sql)) {
                st.setString(1, applicantKey);
                int index = 2;
                if (after != null) {
                    st.setString(index++, after);
                }
                if (through != null) {
                    st.setString(index, through);
                }
                st.setMaxRows(limit);
                st.setFetchSize(Math.min(limit, 100));
                try (var rs = st.executeQuery()) {
                    while (rs.next()) {
                        rows.add(read(rs));
                    }
                }
            }
            return rows;
        });
    }

    @FunctionalInterface
    public interface ShipmentProcessor {
        Status process(Stored row) throws SQLException;
    }

    public Status processPending(String id, ShipmentProcessor shipment) throws SQLException {
        return db.transaction(c -> {
            // 목록을 읽은 뒤 주소나 상태가 바뀔 수 있다. 잠긴 주문은 다음 순회에서 확인한다.
            Stored current;
            try (var st = c.prepareStatement("""
                    SELECT * FROM ORDER_TB WHERE APPLICANT_KEY=? AND ORDER_ID=?
                      AND STATUS='PENDING' FOR UPDATE SKIP LOCKED
                    """)) {
                st.setString(1, applicantKey);
                st.setString(2, id);
                try (var rs = st.executeQuery()) {
                    if (!rs.next()) {
                        return null;
                    }
                    current = read(rs);
                }
            }
            // 배송 DB가 먼저 커밋한다. 주문 갱신에 실패하면 다음 순회에서 기존 배송과 대조한다.
            Status state = shipment.process(current);
            if (state != Status.SENT && state != Status.BLOCKED) {
                throw new IllegalArgumentException();
            }
            try (var st = c.prepareStatement("""
                    UPDATE ORDER_TB SET STATUS=?
                    WHERE ORDER_ID=? AND APPLICANT_KEY=? AND STATUS='PENDING'
                    """)) {
                st.setString(1, state.name());
                st.setString(2, id);
                st.setString(3, applicantKey);
                if (st.executeUpdate() != 1) {
                    throw new SQLException("order status update failed");
                }
            }
            return state;
        });
    }

    private Stored read(ResultSet rs) throws SQLException {
        var order = new Order(
                rs.getString("ORDER_ID"),
                rs.getString("USER_ID"),
                rs.getString("ITEM_ID"),
                rs.getString("NAME"),
                rs.getString("ADDRESS"),
                rs.getString("ITEM_NAME"),
                rs.getString("PRICE"));
        return new Stored(
                order, Receipt.of("order", applicantKey, order.orderId()), Status.read(rs.getString("STATUS")));
    }

    @Override
    public String toString() {
        return "OrderRepository[redacted]";
    }
}
