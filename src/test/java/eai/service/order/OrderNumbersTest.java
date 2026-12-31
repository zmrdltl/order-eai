package eai.service.order;

import static org.junit.jupiter.api.Assertions.*;

import eai.dto.ParsedOrders;
import eai.model.Receipt;
import eai.repository.OrderRepository;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrderNumbersTest extends OrderTestSupport {
    @TempDir
    Path root;

    @Test
    void onlyOneWriterCanUseTheSameJournalUntilItCloses() throws Exception {
        try (var first = new OrderNumbers(root, orders);
                var other = new OrderNumbers(root, new OrderRepository(orders.db(), "other"))) {
            var failure = assertThrows(org.h2.mvstore.MVStoreException.class, () -> new OrderNumbers(root, orders));
            assertEquals(org.h2.mvstore.DataUtils.ERROR_FILE_LOCKED, failure.getErrorCode());
            assertEquals(
                    "A000",
                    first.reserve("request", "contents", List.of("first"))
                            .get(0)
                            .id());
            assertEquals(
                    "A000",
                    other.reserve("request", "contents", List.of("other"))
                            .get(0)
                            .id());
        }
        try (var reopened = new OrderNumbers(root, orders)) {
            var slots = reopened.reserve("request", "contents", List.of("first", "next"));
            assertFalse(slots.get(0).fresh());
            assertEquals("A001", slots.get(1).id());
        }
    }

    @Test
    void protectsExistingRowsAndReservationsAcrossRestarts() throws Exception {
        orders.accept(sample("A000", 1));
        orders.accept(sample("A002", 1));
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve("request", "contents", List.of("first", "second"));
            assertEquals("A001", slots.get(0).id());
            assertEquals("A003", slots.get(1).id());
            assertTrue(slots.get(0).fresh());
            assertEquals("A004", ids.replace("first").id());
        }
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve("request", "contents", List.of("second", "first"));
            assertFalse(slots.get(0).fresh());
            assertEquals("A003", slots.get(0).id());
            assertEquals("A004", slots.get(1).id());
        }
        try (var ids = new OrderNumbers(root, new OrderRepository(orders.db(), "other"))) {
            assertEquals(
                    "A000",
                    ids.reserve("request", "contents", List.of("second")).get(0).id());
        }
    }

    @Test
    void releaseCannotFreeAnotherReservationOrAnExistingOrder() throws Exception {
        try (var ids = new OrderNumbers(root, orders)) {
            var original = ids.reserve("request", "contents", List.of("failed", "stored"));
            orders.insert(sample(original.get(1).id(), 1));
            ids.release(List.of(original.get(0)));
            ids.release(ids.reserve("request", "contents", List.of("stored")));
            assertEquals(
                    "A000",
                    ids.reserve("request", "contents", List.of("other")).get(0).id());
            ids.release(List.of(original.get(0)));
            assertEquals(
                    "A002",
                    ids.reserve("request", "contents", List.of("next")).get(0).id());
        }
        try (var ids = new OrderNumbers(root, orders)) {
            assertEquals(
                    "A001",
                    ids.reserve("request", "contents", List.of("stored")).get(0).id());
            assertEquals(
                    "A003",
                    ids.reserve("request", "contents", List.of("failed")).get(0).id());
        }
    }

    @Test
    void releaseUnsentSlotsKeepsEarlierReservationsAcrossRestart() throws Exception {
        try (var ids = new OrderNumbers(root, orders)) {
            ids.reserve("request", "contents", List.of("earlier"));
            var slots = ids.reserve("request", "contents", List.of("attempted", "unsent-a", "earlier", "unsent-b"));
            ids.release(slots.subList(1, slots.size()));
        }
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve("request", "contents", List.of("earlier", "attempted", "new-a", "new-b"));
            assertEquals(
                    List.of("A000", "A001", "A002", "A003"),
                    slots.stream().map(OrderNumbers.Slot::id).toList());
            assertEquals(
                    List.of(false, false, true, true),
                    slots.stream().map(OrderNumbers.Slot::fresh).toList());
        }
    }

    @Test
    void legacyReservationBlocksOnlyItsOriginalKeyAndKeepsItsNumber() throws Exception {
        var line = new ParsedOrders.Line(1, "demo", "SKU42", "테스트", "가상 배송지", "연필", "1200");
        var input = new ParsedOrders("xml", List.of(line), 0, 0, List.of());
        String scope = Receipt.of("numbers", orders.applicantKey(), "");
        try (var store =
                org.h2.mvstore.MVStore.open(root.resolve(scope + ".mv.db").toString())) {
            store.openMap("lines").put(Receipt.of("line", "old", "demo\0SKU42"), 0);
        }
        try (var ids = new OrderNumbers(root, orders)) {
            assertThrows(OrderService.RequestConflict.class, () -> ids.checkLegacy("old", input));
            ids.checkLegacy("new", input);
            assertEquals(
                    "A001",
                    ids.reserve("request", "contents", List.of("two.1")).get(0).id());
        }
    }

    @Test
    void rollbackAfterRestartReleasesOnlyUnconfirmedNumbers() throws Exception {
        var tokens = List.of("saved", "pending");
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve("request", "contents", tokens);
            ids.confirm(List.of(slots.get(0)));
        }
        try (var ids = new OrderNumbers(root, orders)) {
            var recovered = ids.reserve("request", "contents", tokens);
            ids.releaseRolledBack(recovered);
            assertEquals("A000", ids.assignedId("saved"));
            assertNull(ids.assignedId("pending"));
            assertEquals(
                    "A001", ids.reserve("next", "file", List.of("new")).get(0).id());
        }
    }

    @Test
    void concurrentReservationsSurviveRestart() throws Exception {
        List<List<OrderNumbers.Slot>> writes;
        try (var ids = new OrderNumbers(root, orders)) {
            writes = race(16, i -> ids.reserve("request", "contents", List.of("t" + i, "u" + i)));
        }
        try (var ids = new OrderNumbers(root, orders)) {
            for (int i = 0; i < writes.size(); i++) {
                var again = ids.reserve("request", "contents", List.of("t" + i, "u" + i));
                assertEquals(
                        writes.get(i).stream().map(OrderNumbers.Slot::id).toList(),
                        again.stream().map(OrderNumbers.Slot::id).toList());
                assertTrue(again.stream().noneMatch(OrderNumbers.Slot::fresh));
            }
        }
    }

    @Test
    void allocationIsUniqueAndReplaysStillWorkWhenFull() throws Exception {
        try (var ids = new OrderNumbers(root, orders)) {
            var result = race(24, i -> ids.reserve("request", "contents", List.of("same", "n" + i)));
            assertEquals(1, result.stream().filter(pair -> pair.get(0).fresh()).count());
            assertEquals(
                    24, result.stream().map(pair -> pair.get(1).id()).distinct().count());
            var tokens = IntStream.range(25, OrderNumbers.LIMIT - 1)
                    .mapToObj(i -> "n" + i)
                    .toList();
            ids.reserve("request", "contents", tokens);
            assertThrows(OrderNumbers.Exhausted.class, () -> ids.reserve("oversize", "contents", List.of("x", "y")));
            assertFalse(ids.matches("oversize", "contents"));
            assertEquals(
                    "Z999",
                    ids.reserve("request", "contents", List.of("final")).get(0).id());
            assertThrows(OrderNumbers.Exhausted.class, () -> ids.reserve("request", "contents", List.of("x")));
            assertFalse(
                    ids.reserve("request", "contents", List.of("final")).get(0).fresh());
        }
    }
}
