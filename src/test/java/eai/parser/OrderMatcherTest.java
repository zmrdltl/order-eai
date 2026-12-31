package eai.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import eai.dto.OrderIssue;
import eai.dto.ParsedOrders;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderMatcherTest {
    @Test
    void matchesByCustomerAndPreservesEachOriginalIndex() {
        var matcher = new OrderMatcher();
        matcher.addItem("b", "p", "펜", "500");
        matcher.addItem("c", "p", "펜", "500");
        matcher.addItem("a", "p", "펜", "500");
        matcher.addHeader("b", "둘", "부산");
        matcher.addHeader("d", "넷", "대전");
        matcher.addHeader("a", "하나", "서울");

        var result = matcher.match();
        assertEquals(
                List.of(
                        new ParsedOrders.Line(1, "b", "p", "둘", "부산", "펜", "500"),
                        new ParsedOrders.Line(2, "c", "p", null, null, "펜", "500"),
                        new ParsedOrders.Line(3, "a", "p", "하나", "서울", "펜", "500")),
                result.lines());
        assertEquals(1, result.unmatchedItems());
        assertEquals(1, result.unusedHeaders());
        assertEquals(List.of(new OrderIssue("MISSING_HEADER", 2), new OrderIssue("UNUSED_HEADER", 2)), result.issues());
    }

    @Test
    void rejectsAmbiguousMatches() {
        var matcher = new OrderMatcher();
        assertThrows(IllegalArgumentException.class, matcher::match);
        matcher.addHeader("a", "하나", "서울");
        matcher.addItem("a", "p", "펜", "500");
        assertThrows(IllegalArgumentException.class, () -> matcher.addHeader("a", "둘", "부산"));
        matcher.addItem("a", "p", "펜", "600");
        assertEquals(
                List.of("500", "600"),
                matcher.match().lines().stream().map(ParsedOrders.Line::price).toList());
    }
}
