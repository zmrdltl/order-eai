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
import eai.repository.OrderRepository.InsertFailed;
import eai.service.order.OrderNumbers.Slot;
import java.io.IOException;
import java.io.Serial;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.h2.mvstore.MVStoreException;

/** 요청 전체를 대조한 뒤 상품 순번별로 주문을 저장한다. */
public final class OrderService implements AutoCloseable {
    public static final String UNAVAILABLE = "ORDER_NUMBERS_UNAVAILABLE";
    public static final String EXHAUSTED = "ORDER_NUMBERS_EXHAUSTED";
    public static final String MISSING_HISTORY = "ORDER_HISTORY_MISSING";

    public static final class IncompatibleHistory extends IOException {
        @Serial
        private static final long serialVersionUID = 1L;
    }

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
        var state = orders.findStatus(id);
        return state == null ? null : new OrderStatus(state.name(), Receipt.of("order", orders.applicantKey(), id));
    }

    public static final class RequestConflict extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    public OrderResult accept(ParsedOrders input, String key, String trace) throws JournalUnavailable, RequestConflict {
        String request = Receipt.of("request", key, "");
        var progress = new Progress(input, trace);
        var tokens =
                input.lines().stream().map(line -> request + "." + line.index()).toList();
        try {
            if (numbers.matches(request, input.fingerprint())) {
                var confirmed = numbers.confirmedSlots(tokens);
                if (confirmed.size() == tokens.size()) {
                    progress.save(confirmed, true);
                    return progress.result();
                }
            }
            synchronized (locks[Math.floorMod(request.hashCode(), locks.length)]) {
                progress.reserveAndSave(request, tokens);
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
        private String failure;

        Progress(ParsedOrders input, String trace) {
            this.input = input;
            this.trace = trace;
            rows = new ArrayList<>(input.lines().size());
            issues = new ArrayList<>(input.issues());
            for (var issue : issues) {
                logIssue(issue);
            }
        }

        void reserveAndSave(String request, List<String> tokens) throws RequestConflict {
            try {
                save(numbers.reserve(request, input.fingerprint(), tokens), false);
            } catch (OrderNumbers.Exhausted full) {
                reportExisting(tokens);
            }
        }

        // 신규 저장을 중단해도 배정 기록과 원본이 남은 주문은 조회해 응답에 포함한다.
        private void reportExisting(List<String> tokens) {
            for (int i = 0; i < tokens.size(); i++) {
                var line = input.lines().get(i);
                String id = numbers.assignedId(tokens.get(i));
                try {
                    var stored = id == null ? null : orders.lookup(id);
                    if (stored == null) {
                        issue(EXHAUSTED, line.index());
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

        void save(List<Slot> slots, boolean confirmed) {
            Map<String, OrderRepository.Stored> stored;
            try {
                var ids = slots.stream()
                        .filter(slot -> !slot.fresh())
                        .map(Slot::id)
                        .toList();
                stored = orders.lookupAll(ids);
            } catch (OrderRepository.ReplayLookupFailed lookup) {
                failure = Order.Outcome.ORDER_REPLAY_LOOKUP.name();
                audit.accept(
                        "order " + trace + " " + failure + " " + Database.errorCode(lookup) + " 기존 주문을 조회하지 못했습니다.");
                numbers.release(slots);
                return;
            }
            var writes = new ArrayList<Integer>();
            for (int i = 0; i < slots.size(); i++) {
                var slot = slots.get(i);
                var line = input.lines().get(i);
                var existing = stored.get(slot.id());
                if (slot.fresh() || existing == null && numbers.isPending(slot)) {
                    writes.add(i);
                    continue;
                }
                if (existing == null) {
                    issue(MISSING_HISTORY, line.index());
                    numbers.release(slots);
                    return;
                }
                var prior = existing.compare(line.order(slot.id()));
                recordRow(new Row(line.index(), slot.id(), prior.receipt(), prior.result()));
                if (prior.result() == Order.Outcome.CONFLICT) {
                    numbers.release(slots);
                    return;
                }
            }
            if (!writes.isEmpty() && !insert(slots, writes)) {
                return;
            }
            // DB 커밋 뒤에만 성공을 알린다. 번호 기록에 실패해도 확정된 주문은 응답에 남긴다.
            for (int i : writes) {
                var slot = slots.get(i);
                String receipt = Receipt.of("order", orders.applicantKey(), slot.id());
                recordRow(new Row(input.lines().get(i).index(), slot.id(), receipt, Order.Outcome.CREATED));
            }
            if (!confirmed) {
                numbers.confirm(slots);
            }
        }

        private boolean insert(List<Slot> slots, List<Integer> writes) {
            while (true) {
                var ordersToInsert = writes.stream()
                        .map(i -> input.lines().get(i).order(slots.get(i).id()))
                        .toList();
                try {
                    orders.insertAll(ordersToInsert);
                    return true;
                } catch (InsertFailed rejected) {
                    if (rejected.getSuppressed().length != 0) {
                        unknown(slots, writes, rejected);
                        return false;
                    }
                    if (Database.duplicate(rejected)) {
                        try {
                            if (replaceOccupied(slots, writes)) {
                                continue;
                            }
                        } catch (OrderNumbers.Exhausted full) {
                            numbers.release(slots);
                            for (int i : writes) {
                                issue(EXHAUSTED, input.lines().get(i).index());
                            }
                            return false;
                        } catch (OrderRepository.ReplayLookupFailed lookup) {
                            unknown(slots, writes, lookup);
                            return false;
                        }
                    }
                    var reason = rejected.tooLong() ? Order.Outcome.FIELD_TOO_LONG : Order.Outcome.ORDER_ACCEPT_ERROR;
                    failure = reason.name();
                    audit.accept("order " + trace + " ROLLED_BACK " + Database.errorCode(rejected)
                            + " 이번 요청의 신규 주문 저장을 취소했습니다.");
                    for (int j = 0; j < writes.size(); j++) {
                        int i = writes.get(j);
                        rejectedRow(i, slots.get(i), j == rejected.position() ? reason : Order.Outcome.ROLLED_BACK);
                    }
                    numbers.releaseRolledBack(writes.stream().map(slots::get).toList());
                    return false;
                } catch (Database.ConnectionUnavailable offline) {
                    audit.accept("order " + trace + " CONNECTION_UNAVAILABLE " + Database.errorCode(offline)
                            + " 주문 DB에 연결하지 못했습니다.");
                    for (int i : writes) {
                        rejectedRow(i, slots.get(i), Order.Outcome.ORDER_ACCEPT_ERROR);
                    }
                    numbers.release(slots);
                    return false;
                } catch (SQLException uncertain) {
                    unknown(slots, writes, uncertain);
                    return false;
                }
            }
        }

        // JDBC 드라이버가 실패한 행을 알려주지 않아도 롤백 후 실제 점유된 번호만 바꾼다.
        private boolean replaceOccupied(List<Slot> slots, List<Integer> writes)
                throws OrderRepository.ReplayLookupFailed, OrderNumbers.Exhausted {
            var ids = writes.stream().map(i -> slots.get(i).id()).toList();
            var occupied = orders.lookupAll(ids);
            for (int i : writes) {
                Slot slot = slots.get(i);
                if (occupied.containsKey(slot.id())) {
                    slots.set(i, numbers.replace(slot.token()));
                }
            }
            return !occupied.isEmpty();
        }

        private void unknown(List<Slot> slots, List<Integer> writes, SQLException cause) {
            // 커밋 응답이 유실됐을 수 있어 같은 키로 재시도할 때까지 예약을 보존한다.
            failure = cause instanceof OrderRepository.ReplayLookupFailed
                    ? "ORDER_REPLAY_LOOKUP"
                    : "ORDER_COMMIT_UNKNOWN";
            for (int i : writes) {
                recordRow(failedLine(input.lines().get(i).index(), slots.get(i).id(), cause));
            }
        }

        private void rejectedRow(int i, Slot slot, Order.Outcome reason) {
            String receipt = Receipt.of("rejected", orders.applicantKey(), slot.token());
            recordRow(new Row(input.lines().get(i).index(), null, receipt, reason));
        }

        private void recordRow(Row row) {
            rows.add(row);
            String message = switch (row.status()) {
                case CREATED -> "주문을 저장했습니다.";
                case REPLAY -> "기존 주문을 확인했습니다.";
                case CONFLICT -> "기존 주문과 내용이 다릅니다.";
                case FIELD_TOO_LONG -> "저장할 수 있는 길이를 넘었습니다.";
                case ROLLED_BACK -> "저장을 취소했습니다.";
                case ORDER_ACCEPT_ERROR -> "주문 저장을 확인하지 못했습니다.";
                case ORDER_REPLAY_LOOKUP -> "기존 주문을 조회하지 못했습니다.";
            };
            audit.accept("order " + trace + " " + row.status() + " " + row.receipt() + " item=" + row.itemIndex() + " "
                    + message);
        }

        private void issue(String code, int index) {
            var issue = new OrderIssue(code, index);
            issues.add(issue);
            logIssue(issue);
        }

        private void logIssue(OrderIssue issue) {
            audit.accept("order " + trace + " " + issue.code() + " index=" + issue.index() + " " + issue.message());
        }

        OrderResult result() {
            if (rows.size() < input.lines().size()) {
                // 고객 순번은 상품 순번과 섞지 않는다.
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
            rows.sort(java.util.Comparator.comparingInt(Row::itemIndex));
            int saved = 0;
            for (Row row : rows) {
                if (row.status() == Order.Outcome.CREATED || row.status() == Order.Outcome.REPLAY) {
                    saved++;
                }
            }
            return new OrderResult(
                    rows, input.lines().size(), saved, input.unmatchedItems(), input.unusedHeaders(), issues, failure);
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
