package eai.repository;

import static eai.model.Order.Outcome.*;
import static eai.repository.TestDatabases.scalar;
import static org.junit.jupiter.api.Assertions.*;

import eai.parser.OrderXmlParser;
import eai.service.order.OrderTestSupport;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

class OrderRepositoryTest extends OrderTestSupport {
    @Test
    void statusLookupDistinguishesMissingAndUnknownAndRespectsApplicantKey() throws Exception {
        orders.accept(sample("A001", 1));
        var other = new OrderRepository(orders.db(), "other");
        assertNull(other.findStatus("A001"));
        assertEquals(OrderRepository.Status.PENDING, orders.findStatus("A001"));
        orders.db().transaction(c -> update(c, "UPDATE ORDER_TB SET STATUS=NULL"));
        assertEquals(OrderRepository.Status.UNKNOWN, orders.findStatus("A001"));
        assertNull(orders.findStatus("A002"));
    }

    @Test
    void concurrentReplayFromSeparateInstances() throws Exception {
        var results = race(32, i -> new OrderRepository(orders.db(), "demo").accept(sample("A001", 10)));
        assertEquals(1, results.stream().filter(r -> r.result() == CREATED).count());
        assertEquals(31, results.stream().filter(r -> r.result() == REPLAY).count());
        assertEquals(
                1,
                results.stream()
                        .map(OrderRepository.Acceptance::receipt)
                        .distinct()
                        .count());
        assertEquals(1, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB"));
    }

    @Test
    void oneWinnerAcrossConflictingPrices() throws Exception {
        var results = race(20, i -> orders.accept(sample("B001", i + 1)));
        assertEquals(1, results.stream().filter(r -> r.result() == CREATED).count());
        assertEquals(19, results.stream().filter(r -> r.result() == CONFLICT).count());
        int winner = Integer.parseInt(orders.find("B001").order().price());
        assertEquals(CREATED, results.get(winner - 1).result());
    }

    @Test
    void replayReadsMoreThanOnePageAndOnlyTheCurrentApplicant() throws Exception {
        var rows = java.util.stream.IntStream.range(0, 501)
                .mapToObj(i -> sample("A%03d".formatted(i), i))
                .toList();
        orders.insertAll(rows);
        var other = new OrderRepository(orders.db(), "other");
        other.insert(sample("A000", 42));
        other.insert(sample("A501", 42));
        var ids = java.util.stream.IntStream.range(0, 502)
                .mapToObj(i -> "A%03d".formatted(i))
                .toList();
        var found = orders.lookupAll(ids);
        assertEquals(501, found.size());
        assertEquals("0", found.get("A000").order().price());
        assertEquals("500", found.get("A500").order().price());
        assertFalse(found.containsKey("A501"));
    }

    @Test
    void aRolledBackWriteCannotBeSeen() throws Exception {
        orders.accept(sample("A001", 1));
        assertThrows(
                SQLException.class,
                () -> orders.db().transaction(c -> {
                    update(c, "UPDATE ORDER_TB SET PRICE='33'");
                    throw new SQLException("simulated rollback");
                }));
        assertEquals("1", orders.find("A001").order().price());
    }

    @Test
    void uniqueViolationIsNotAnyIntegrityFailure() {
        assertTrue(Database.duplicate(new SQLException("duplicate", "23000", 1)));
        assertFalse(Database.duplicate(new SQLException("foreign key", "23000", 2291)));
        assertFalse(Database.duplicate(new SQLException("connection", "08000", 0)));
    }

    @Test
    void preservesTheOriginalTextOfPriceAcrossReplays() throws Exception {
        var document = XML;
        var input = new OrderXmlParser()
                .parse(document.replace("1200", "001200").getBytes(StandardCharsets.UTF_8), null)
                .lines()
                .get(0)
                .order("A001");
        var accepted = orders.accept(input);
        assertEquals("001200", orders.find("A001").order().price());
        var restarted = new OrderRepository(orders.db(), orders.applicantKey());
        assertEquals(accepted.receipt(), restarted.accept(input).receipt());
        assertEquals(
                CONFLICT,
                restarted
                        .accept(new OrderXmlParser()
                                .parse(document.getBytes(StandardCharsets.UTF_8), null)
                                .lines()
                                .get(0)
                                .order("A001"))
                        .result());
    }

    @Test
    void applicantKeyUsesTheFullColumnWidth() throws Exception {
        String key = "x".repeat(100);
        var other = new OrderRepository(orders.db(), key);
        assertEquals(CREATED, other.accept(sample("A001", 1)).result());
        assertNotEquals(
                other.find("A001").receipt(), orders.accept(sample("A001", 1)).receipt());
        assertThrows(IllegalArgumentException.class, () -> new OrderRepository(orders.db(), key + "x"));
    }

    @Test
    void unknownStatusCannotBeWrittenOrSynced() throws Exception {
        orders.accept(sample("A001", 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> orders.processPending("A001", row -> OrderRepository.Status.UNKNOWN));
        assertThrows(
                IllegalArgumentException.class,
                () -> orders.processPending("A001", row -> OrderRepository.Status.PENDING));
        orders.db().transaction(c -> update(c, "UPDATE ORDER_TB SET STATUS='OTHER'"));
        assertEquals(OrderRepository.Status.UNKNOWN, orders.find("A001").state());
        assertTrue(orders.pending(null, 10).isEmpty());
    }

    @Test
    void nullableColumnsCanBeReadWithoutInventingValues() throws Exception {
        orders.db()
                .transaction(c -> update(c, "INSERT INTO ORDER_TB (ORDER_ID, APPLICANT_KEY) VALUES ('A001', 'demo')"));
        var row = orders.find("A001");
        assertNull(row.order().price());
        assertEquals(OrderRepository.Status.UNKNOWN, row.state());
        assertEquals(1, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB WHERE STATUS IS NULL"));
        assertEquals(CONFLICT, orders.accept(sample("A001", 1)).result());
    }
}
