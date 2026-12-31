package eai.dto;

import eai.model.Order;
import java.util.List;

public record OrderResult(List<Row> rows, int unmatchedItems, int unusedHeaders, List<OrderIssue> issues) {
    public record Row(int itemIndex, String orderId, String receipt, Order.Outcome status) {}

    public OrderResult {
        rows = List.copyOf(rows);
        issues = List.copyOf(issues);
    }
}
