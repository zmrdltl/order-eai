package eai.parser;

import eai.dto.OrderIssue;
import eai.dto.ParsedOrders;
import eai.dto.ParsedOrders.Line;
import eai.model.Order;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/** XML에 나타난 순서와 무관하게 USER_ID로 고객과 상품을 연결한다. */
final class OrderMatcher {
    private record Header(int index, String name, String address) {}

    private record Item(int index, String userId, String itemId, String itemName, String price) {}

    private final Map<String, Header> headers = new LinkedHashMap<>();
    private final Map<String, Item> items = new TreeMap<>();

    void addHeader(String userId, String name, String address) {
        Order.checkText(name);
        Order.checkText(address);
        var header = new Header(headers.size() + 1, name, address);
        if (!Order.CODE.matcher(userId).matches() || headers.putIfAbsent(userId, header) != null) {
            throw new IllegalArgumentException();
        }
    }

    void addItem(String userId, String itemId, String itemName, String price) {
        Order.checkText(itemName);
        var item = new Item(items.size() + 1, userId, itemId, itemName, price);
        if (!Order.CODE.matcher(userId).matches()
                || !Order.CODE.matcher(itemId).matches()
                || !Order.PRICE.matcher(price).matches()
                || items.putIfAbsent(userId + "\0" + itemId, item) != null) {
            throw new IllegalArgumentException();
        }
    }

    ParsedOrders match() {
        if (items.isEmpty() && headers.isEmpty()) {
            throw new IllegalArgumentException();
        }
        var lines = new ArrayList<Line>();
        var used = new HashSet<String>();
        var issues = new ArrayList<OrderIssue>();
        // 처리 순서는 고객·상품 순이다. 오류 위치는 원문에서 고객과 상품을 각각 센 순번이다.
        for (var item : items.values()) {
            var header = headers.get(item.userId());
            if (header == null) {
                issues.add(new OrderIssue("MISSING_HEADER", item.index()));
                continue;
            }
            used.add(item.userId());
            lines.add(new Line(
                    item.index(),
                    item.userId(),
                    item.itemId(),
                    header.name(),
                    header.address(),
                    item.itemName(),
                    item.price()));
        }
        headers.forEach((userId, header) -> {
            if (!used.contains(userId)) {
                issues.add(new OrderIssue("UNUSED_HEADER", header.index()));
            }
        });
        return new ParsedOrders(lines, items.size() - lines.size(), headers.size() - used.size(), issues);
    }
}
