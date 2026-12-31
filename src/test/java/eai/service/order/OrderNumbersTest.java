package eai.service.order;

import static org.junit.jupiter.api.Assertions.*;

import eai.dto.ParsedOrders;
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
            assertEquals("A000", first.reserve(List.of("first")).get(0).id());
            assertEquals("A000", other.reserve(List.of("other")).get(0).id());
        }
        try (var reopened = new OrderNumbers(root, orders)) {
            var slots = reopened.reserve(List.of("first", "next"));
            assertFalse(slots.get(0).fresh());
            assertEquals("A001", slots.get(1).id());
        }
    }

    @Test
    void protectsExistingRowsAndReservationsAcrossRestarts() throws Exception {
        orders.accept(sample("A000", 1));
        orders.accept(sample("A002", 1));
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve(List.of("first", "second"));
            assertEquals("A001", slots.get(0).id());
            assertEquals("A003", slots.get(1).id());
            assertTrue(slots.get(0).fresh());
            assertEquals("A004", ids.replace("first").id());
        }
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve(List.of("second", "first"));
            assertFalse(slots.get(0).fresh());
            assertEquals("A003", slots.get(0).id());
            assertEquals("A004", slots.get(1).id());
        }
        try (var ids = new OrderNumbers(root, new OrderRepository(orders.db(), "other"))) {
            assertEquals("A000", ids.reserve(List.of("second")).get(0).id());
        }
    }

    @Test
    void releaseCannotFreeAnotherReservationOrAnExistingOrder() throws Exception {
        try (var ids = new OrderNumbers(root, orders)) {
            var original = ids.reserve(List.of("failed", "stored"));
            orders.insert(sample(original.get(1).id(), 1));
            ids.release(List.of(original.get(0)));
            ids.release(ids.reserve(List.of("stored")));
            assertEquals("A000", ids.reserve(List.of("other")).get(0).id());
            ids.release(List.of(original.get(0)));
            assertEquals("A002", ids.reserve(List.of("next")).get(0).id());
        }
        try (var ids = new OrderNumbers(root, orders)) {
            assertEquals("A001", ids.reserve(List.of("stored")).get(0).id());
            assertEquals("A003", ids.reserve(List.of("failed")).get(0).id());
        }
    }

    @Test
    void releaseUnsentSlotsKeepsEarlierReservationsAcrossRestart() throws Exception {
        try (var ids = new OrderNumbers(root, orders)) {
            ids.reserve(List.of("earlier"));
            var slots = ids.reserve(List.of("attempted", "unsent-a", "earlier", "unsent-b"));
            ids.release(slots.subList(1, slots.size()));
        }
        try (var ids = new OrderNumbers(root, orders)) {
            var slots = ids.reserve(List.of("earlier", "attempted", "new-a", "new-b"));
            assertEquals(
                    List.of("A000", "A001", "A002", "A003"),
                    slots.stream().map(OrderNumbers.Slot::id).toList());
            assertEquals(
                    List.of(false, false, true, true),
                    slots.stream().map(OrderNumbers.Slot::fresh).toList());
        }
    }

    @Test
    void oldKeylessOrdersAreNotTreatedAsNewPurchases() throws Exception {
        var line = new ParsedOrders.Line(1, "demo", "SKU42", "테스트", "가상 배송지", "연필", "1200");
        try (var ids = new OrderNumbers(root, orders)) {
            var slot = ids.reserve(List.of(OrderNumbers.token("", line))).get(0);
            orders.insert(line.order(slot.id()));
        }
        try (var ids = new OrderNumbers(root, orders)) {
            assertTrue(ids.missingHistory(line, OrderNumbers.token("new-key", line)));
        }
    }

    @Test
    void concurrentReservationsSurviveRestart() throws Exception {
        List<List<OrderNumbers.Slot>> writes;
        try (var ids = new OrderNumbers(root, orders)) {
            writes = race(16, i -> ids.reserve(List.of("t" + i, "u" + i)));
        }
        try (var ids = new OrderNumbers(root, orders)) {
            for (int i = 0; i < writes.size(); i++) {
                var again = ids.reserve(List.of("t" + i, "u" + i));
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
            var result = race(24, i -> ids.reserve(List.of("same", "n" + i)));
            assertEquals(1, result.stream().filter(pair -> pair.get(0).fresh()).count());
            assertEquals(
                    24, result.stream().map(pair -> pair.get(1).id()).distinct().count());
            var tokens = IntStream.range(25, OrderNumbers.LIMIT - 1)
                    .mapToObj(i -> "n" + i)
                    .toList();
            ids.reserve(tokens);
            assertThrows(OrderNumbers.Exhausted.class, () -> ids.reserve(List.of("x", "y")));
            assertEquals("Z999", ids.reserve(List.of("final")).get(0).id());
            assertThrows(OrderNumbers.Exhausted.class, () -> ids.reserve(List.of("x")));
            assertFalse(ids.reserve(List.of("final")).get(0).fresh());
        }
    }
}
