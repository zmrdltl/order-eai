package eai.dto;

import eai.model.Order;
import java.util.List;

public record ParsedOrders(
        String fingerprint, List<Line> lines, int unmatchedItems, int unusedHeaders, List<OrderIssue> issues) {
    public ParsedOrders {
        lines = List.copyOf(lines);
        issues = List.copyOf(issues);
    }

    public record Line(
            int index, String userId, String itemId, String name, String address, String itemName, String price) {
        public Order order(String number) {
            return new Order(number, userId, itemId, name, address, itemName, price);
        }

        @Override
        public String toString() {
            return "Line[index=" + index + "]";
        }
    }
}
