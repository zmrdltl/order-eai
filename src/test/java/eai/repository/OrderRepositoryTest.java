package eai.repository;

import static eai.model.Order.Outcome.*;
import static eai.repository.TestDatabases.scalar;
import static org.junit.jupiter.api.Assertions.*;

import eai.parser.OrderXmlParser;
import eai.service.order.OrderTestSupport;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderRepositoryTest extends OrderTestSupport {
    @Test
    void statusLookupDistinguishesMissingAndUnknownAndRespectsApplicantKey() throws Exception {
        seed(sample("A001", 1));
        var other = new OrderRepository(orders.db(), "other");
        assertNull(other.findStatus("A001"));
        assertEquals(OrderRepository.Status.PENDING, orders.findStatus("A001"));
        orders.db().transaction(c -> update(c, "UPDATE ORDER_TB SET STATUS=NULL"));
        assertEquals(OrderRepository.Status.UNKNOWN, orders.findStatus("A001"));
        assertNull(orders.findStatus("A002"));
    }

    @Test
    void concurrentInsertsUseTheSamePrimaryKeyAcrossInstances() throws Exception {
        var input = sample("A001", 10);
        var results = race(32, i -> insertOnce(new OrderRepository(orders.db(), "demo"), input));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, scalar(orders.db(), "SELECT COUNT(*) FROM ORDER_TB"));
        assertEquals(REPLAY, orders.find("A001").compare(input).result());
    }

    @Test
    void oneWinnerAcrossConflictingPrices() throws Exception {
        var results = race(20, i -> insertOnce(orders, sample("B001", i + 1)));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        var stored = orders.find("B001");
        for (int i = 0; i < results.size(); i++) {
            assertEquals(
                    results.get(i) ? REPLAY : CONFLICT,
                    stored.compare(sample("B001", i + 1)).result());
        }
    }

    @Test
    void replayReadsMoreThanOnePageAndOnlyTheCurrentApplicant() throws Exception {
        var rows = java.util.stream.IntStream.range(0, 501)
                .mapToObj(i -> sample("A%03d".formatted(i), i))
                .toList();
        orders.insertAll(rows);
        var other = new OrderRepository(orders.db(), "other");
        other.insertAll(List.of(sample("A000", 42), sample("A501", 42)));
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
        seed(sample("A001", 1));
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
        seed(input);
        var accepted = orders.find("A001");
        assertEquals("001200", orders.find("A001").order().price());
        var restarted = new OrderRepository(orders.db(), orders.applicantKey());
        var stored = restarted.lookup("A001");
        assertEquals(accepted.receipt(), stored.receipt());
        assertEquals(REPLAY, stored.compare(input).result());
        assertEquals(
                CONFLICT,
                stored.compare(new OrderXmlParser()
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
        other.insertAll(List.of(sample("A001", 1)));
        seed(sample("A001", 1));
        assertNotEquals(other.find("A001").receipt(), orders.find("A001").receipt());
        assertThrows(IllegalArgumentException.class, () -> new OrderRepository(orders.db(), key + "x"));
    }

    @Test
    void unknownStatusCannotBeWrittenOrSynced() throws Exception {
        seed(sample("A001", 1));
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
        assertEquals(CONFLICT, row.compare(sample("A001", 1)).result());
    }
}
