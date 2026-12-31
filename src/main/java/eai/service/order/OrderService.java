package eai.service.order;

import eai.dto.OrderIssue;
import eai.dto.OrderResult;
import eai.dto.OrderResult.Row;
import eai.dto.OrderStatus;
import eai.dto.ParsedOrders;
import eai.model.Order;
import eai.model.Receipt;
import eai.repository.Database;
import eai.repository.OrderRepository;
import eai.service.order.OrderNumbers.Slot;
import java.io.IOException;
import java.io.Serial;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.h2.mvstore.MVStoreException;

/** 상품별로 주문을 저장하고 재전송 여부와 주문 상태를 확인한다. */
public final class OrderService implements AutoCloseable {
    public static final String UNAVAILABLE = "ORDER_NUMBERS_UNAVAILABLE";
    public static final String EXHAUSTED = "ORDER_NUMBERS_EXHAUSTED";
    public static final String MISSING_HISTORY = "ORDER_HISTORY_MISSING";

    public static final class JournalUnavailable extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;

        private final transient OrderResult partial;

        public OrderResult partial() {
            return partial;
        }

        JournalUnavailable(Throwable cause, OrderResult partial) {
            super(cause);
            this.partial = partial;
        }
    }

    private final OrderRepository orders;
    private final OrderNumbers numbers;
    private final Consumer<String> audit;
    private final Object[] locks = Stream.generate(Object::new).limit(128).toArray();

    public OrderService(OrderRepository orders, Path numberDirectory, Consumer<String> audit)
            throws IOException, SQLException {
        this.orders = orders;
        this.numbers = new OrderNumbers(numberDirectory, orders);
        this.audit = audit;
    }

    @Override
    public void close() {
        numbers.close();
    }

    public OrderStatus findStatus(String id) throws SQLException {
        var row = orders.find(id);
        return row == null ? null : new OrderStatus(row.state().name(), row.receipt());
    }

    public OrderResult accept(ParsedOrders input, String key, String trace) throws JournalUnavailable {
        var progress = new Progress(input, trace);
        var tokens = input.lines().stream()
                .map(line -> OrderNumbers.token(key, line))
                .toList();
        try {
            // 확인된 번호만 재사용한다. 주문 내용은 매번 DB에서 대조한다.
            var confirmed = numbers.confirmedSlots(tokens);
            if (confirmed.size() == tokens.size()) {
                progress.save(confirmed);
            } else {
                synchronized (locks[Math.floorMod(key.hashCode(), locks.length)]) {
                    progress.reserveAndSave(tokens);
                }
            }
        } catch (MVStoreException unavailable) {
            throw new JournalUnavailable(unavailable, progress.result());
        }
        return progress.result();
    }

    // 번호 기록이 중간에 끊겨도 이미 나온 결과는 이 요청이 끝날 때까지 보존한다.
    private final class Progress {
        private final ParsedOrders input;
        private final String trace;
        private final List<Row> rows;
        private final List<OrderIssue> issues;

        Progress(ParsedOrders input, String trace) {
            this.input = input;
            this.trace = trace;
            rows = new ArrayList<>(input.lines().size());
            issues = new ArrayList<>(input.issues());
            for (var issue : issues) {
                logIssue(issue);
            }
        }

        void reserveAndSave(List<String> tokens) {
            if (numbers.hasUntrackedOrders()) {
                for (int i = 0; i < tokens.size(); i++) {
                    if (numbers.missingHistory(input.lines().get(i), tokens.get(i))) {
                        reportExisting(tokens, MISSING_HISTORY);
                        return;
                    }
                }
            }
            try {
                save(numbers.reserve(tokens));
            } catch (OrderNumbers.Exhausted full) {
                reportExisting(tokens, EXHAUSTED);
            }
        }

        // 신규 저장을 중단해도 배정 기록과 원본이 남은 주문은 조회해 응답에 포함한다.
        private void reportExisting(List<String> tokens, String reason) {
            for (int i = 0; i < tokens.size(); i++) {
                var line = input.lines().get(i);
                String id = numbers.assignedId(tokens.get(i));
                try {
                    var stored = id == null ? null : orders.lookup(id);
                    if (stored == null) {
                        if (EXHAUSTED.equals(reason) || numbers.missingHistory(line, tokens.get(i))) {
                            issue(reason, line.index());
                        }
                        continue;
                    }
                    var prior = stored.compare(line.order(id));
                    recordRow(new Row(line.index(), id, prior.receipt(), prior.result()));
                } catch (OrderRepository.ReplayLookupFailed failure) {
                    recordRow(failedLine(line.index(), id, failure));
                    return;
                }
            }
        }

        void save(List<Slot> slots) {
            for (int i = 0; i < slots.size(); i++) {
                var line = input.lines().get(i);
                try {
                    if (saveLine(line, slots.get(i))) {
                        continue;
                    }
                } catch (OrderNumbers.Exhausted full) {
                    issue(EXHAUSTED, line.index());
                }
                // 연결이 끊긴 행은 커밋됐을 수 있다. 시도하지 않은 뒷부분만 돌려준다.
                numbers.release(slots.subList(i + 1, slots.size()));
                return;
            }
        }

        private boolean saveLine(ParsedOrders.Line line, Slot slot) throws OrderNumbers.Exhausted {
            while (true) {
                var order = line.order(slot.id());
                try {
                    // 확정된 번호는 원본이 사라져도 다시 INSERT하지 않는다.
                    if (!slot.fresh() && !numbers.isPending(slot)) {
                        var stored = orders.lookup(slot.id());
                        if (stored == null) {
                            issue(MISSING_HISTORY, line.index());
                            return false;
                        }
                        finishLine(line.index(), slot, stored.compare(order));
                        return true;
                    }
                    var saved = slot.fresh() ? orders.insert(order) : orders.accept(order);
                    if (!saved.numberTaken()) {
                        finishLine(line.index(), slot, saved);
                        return true;
                    }
                } catch (SQLException failure) {
                    if (!slot.fresh() || !Database.duplicate(failure)) {
                        if (slot.fresh() && failure instanceof Database.ConnectionUnavailable) {
                            // 연결을 얻기 전이라 SQL을 실행하지 않았다. 결과가 불명확한 실패는 예약을 유지한다.
                            String receipt = reject(line.index(), slot, Order.Outcome.ORDER_ACCEPT_ERROR);
                            audit.accept("order " + receipt + " CONNECTION_UNAVAILABLE " + Database.errorCode(failure));
                        } else {
                            recordRow(failedLine(line.index(), slot.id(), failure));
                        }
                        return false;
                    }
                }
                try {
                    slot = numbers.replace(slot.token());
                } catch (MVStoreException unavailable) {
                    issue(UNAVAILABLE, line.index());
                    throw unavailable;
                }
            }
        }

        private String reject(int index, Slot slot, Order.Outcome status) {
            String receipt = Receipt.of("rejected", orders.applicantKey(), slot.token());
            recordRow(new Row(index, null, receipt, status));
            numbers.release(List.of(slot));
            return receipt;
        }

        private void finishLine(int index, Slot slot, OrderRepository.Acceptance saved) {
            if (saved.result() == Order.Outcome.FIELD_TOO_LONG) {
                reject(index, slot, saved.result());
                return;
            }
            try {
                if (saved.result() == Order.Outcome.CREATED || saved.result() == Order.Outcome.REPLAY) {
                    numbers.confirm(slot);
                }
            } finally {
                recordRow(new Row(index, slot.id(), saved.receipt(), saved.result()));
            }
        }

        private void recordRow(Row row) {
            rows.add(row);
            audit.accept("order " + trace + " " + row.status() + " " + row.receipt() + " item=" + row.itemIndex());
        }

        private void issue(String code, int index) {
            var issue = new OrderIssue(code, index);
            issues.add(issue);
            logIssue(issue);
        }

        private void logIssue(OrderIssue issue) {
            audit.accept("order " + trace + " " + issue.code() + " index=" + issue.index());
        }

        OrderResult result() {
            if (rows.size() < input.lines().size()) {
                // 처리 순서와 원문 순서가 다르다. 고객 순번은 상품 순번과 섞지 않는다.
                var reported = new BitSet();
                for (var row : rows) {
                    reported.set(row.itemIndex());
                }
                for (var issue : issues) {
                    if (EXHAUSTED.equals(issue.code())
                            || MISSING_HISTORY.equals(issue.code())
                            || UNAVAILABLE.equals(issue.code())) {
                        reported.set(issue.index());
                    }
                }
                for (var line : input.lines()) {
                    if (!reported.get(line.index())) {
                        issue("NOT_PROCESSED", line.index());
                    }
                }
            }
            return new OrderResult(rows, input.unmatchedItems(), input.unusedHeaders(), issues);
        }
    }

    private Row failedLine(int index, String id, SQLException failure) {
        String receipt = Receipt.of("order", orders.applicantKey(), id);
        var stage = failure instanceof OrderRepository.ReplayLookupFailed
                ? Order.Outcome.ORDER_REPLAY_LOOKUP
                : Order.Outcome.ORDER_ACCEPT_ERROR;
        audit.accept("order " + receipt + " " + stage + " " + Database.errorCode(failure));
        return new Row(index, id, receipt, stage);
    }
}
