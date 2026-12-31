package eai.service.order;

import eai.model.Order;
import eai.repository.Database;
import eai.repository.OrderRepository;
import eai.repository.TestDatabases;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

public abstract class OrderTestSupport {
    protected OrderRepository orders;

    public static final String XML = """
            <orders>
              <HEADER><USER_ID>demo</USER_ID><NAME>테스트</NAME><ADDRESS>가상 배송지</ADDRESS></HEADER>
              <ITEM><USER_ID>demo</USER_ID><ITEM_ID>SKU42</ITEM_ID><ITEM_NAME>연필</ITEM_NAME><PRICE>1200</PRICE></ITEM>
            </orders>
            """;

    @BeforeEach
    protected void setup() throws Exception {
        orders = new OrderRepository(TestDatabases.memory("orders"), "demo");
    }

    @AfterEach
    protected void closeOrders() throws SQLException {
        if (orders != null) {
            orders.db().close();
        }
    }

    protected void reserveAllBut(java.nio.file.Path path, int count) throws Exception {
        try (var numbers = new OrderNumbers(path, orders)) {
            numbers.reserve(
                    "prior",
                    "history",
                    java.util.stream.IntStream.range(0, OrderNumbers.LIMIT - count)
                            .mapToObj(i -> "occupied-" + i)
                            .toList());
        }
    }

    protected void seed(Order... rows) throws SQLException {
        orders.insertAll(List.of(rows));
    }

    // 동시 삽입 시험에서 PK 충돌만 구분한다. 그 밖의 오류는 그대로 실패시킨다.
    public static boolean insertOnce(OrderRepository target, Order row) throws SQLException {
        try {
            target.insertAll(List.of(row));
            return true;
        } catch (OrderRepository.InsertFailed failure) {
            if (Database.duplicate(failure)) {
                return false;
            }
            throw failure;
        }
    }

    public static Order sample(String key, long price) {
        return new Order(key, "U1", "SKU42", "sample", "synthetic address", "pencil", Long.toString(price));
    }

    public interface Task<T> {
        T run(int index) throws Exception;
    }

    public static <T> List<T> race(int threads, Task<T> action) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CyclicBarrier(threads);
        try {
            List<Future<T>> pending = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                pending.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return action.run(index);
                }));
            }
            var results = new ArrayList<T>();
            for (var task : pending) {
                results.add(task.get(20, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    protected static int update(Connection c, String sql) throws SQLException {
        try (var st = c.createStatement()) {
            return st.executeUpdate(sql);
        }
    }
}
