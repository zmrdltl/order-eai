package eai.dto;

import eai.model.Order;
import java.util.List;

public record OrderResult(
        List<Row> rows,
        int totalItems,
        int savedItems,
        int unmatchedItems,
        int unusedHeaders,
        List<OrderIssue> issues,
        String failure) {
    public record Row(int itemIndex, String orderId, String receipt, Order.Outcome status) {}

    public OrderResult {
        rows = List.copyOf(rows);
        issues = List.copyOf(issues);
    }
}
