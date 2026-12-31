package eai.parser;

import eai.dto.OrderIssue;
import eai.dto.ParsedOrders;
import eai.dto.ParsedOrders.Line;
import eai.model.Receipt;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** XML에 나타난 순서와 무관하게 USER_ID로 고객과 상품을 연결한다. */
final class OrderMatcher {
    private record Header(int index, String name, String address) {}

    private record Item(int index, String userId, String itemId, String itemName, String price) {}

    private final Map<String, Header> headers = new LinkedHashMap<>();
    private final List<Item> items = new ArrayList<>();
    private final StringBuilder content = new StringBuilder();
    private int headerCount;

    int nextHeaderIndex() {
        return headerCount + 1;
    }

    int nextItemIndex() {
        return items.size() + 1;
    }

    void addHeader(String userId, String name, String address) {
        var prior = headers.putIfAbsent(userId, new Header(++headerCount, name, address));
        if (prior != null && (!prior.name().equals(name) || !prior.address().equals(address))) {
            String field = !prior.name().equals(name) ? "NAME" : "ADDRESS";
            throw new InvalidOrderXml(
                    "HEADER " + headerCount + "번의 " + field + " 값이 같은 고객의 HEADER " + prior.index() + "번과 다릅니다.");
        }
        append("HEADER", userId, name, address);
    }

    void addItem(String userId, String itemId, String itemName, String price) {
        items.add(new Item(nextItemIndex(), userId, itemId, itemName, price));
        append("ITEM", userId, itemId, itemName, price);
    }

    // 연결되지 않은 행도 요청의 일부다. XML에 올 수 없는 NUL로 필드를 구분한다.
    private void append(String... fields) {
        for (String field : fields) {
            content.append(field).append('\0');
        }
    }

    ParsedOrders match() {
        if (items.isEmpty() && headers.isEmpty()) {
            throw new InvalidOrderXml("주문 XML에 HEADER와 ITEM이 모두 없습니다.");
        }
        var lines = new ArrayList<Line>(items.size());
        int missing = 0;
        var used = new HashSet<String>();
        var issues = new ArrayList<OrderIssue>();
        for (var item : items) {
            var header = headers.get(item.userId());
            if (header == null) {
                issues.add(new OrderIssue("MISSING_HEADER", item.index()));
                missing++;
            } else {
                used.add(item.userId());
            }
            lines.add(new Line(
                    item.index(),
                    item.userId(),
                    item.itemId(),
                    header == null ? null : header.name(),
                    header == null ? null : header.address(),
                    item.itemName(),
                    item.price()));
        }
        headers.forEach((userId, header) -> {
            if (!used.contains(userId)) {
                issues.add(new OrderIssue("UNUSED_HEADER", header.index()));
            }
        });
        return new ParsedOrders(
                // 과거에 일부만 접수된 파일을 재전송해도 새 주문을 임의로 추가하지 않는다.
                Receipt.of("xml", missing == 0 ? "" : "keep-unmatched", content.toString()),
                lines,
                missing,
                headers.size() - used.size(),
                issues);
    }
}
