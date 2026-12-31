package eai.service.order;

import eai.dto.ParsedOrders;
import eai.model.Order;
import eai.model.Receipt;
import eai.repository.OrderRepository;
import java.io.IOException;
import java.io.Serial;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.h2.mvstore.MVStore;

/** 주문 DB와 APPLICANT_KEY별로 요청 식별값과 배정한 번호만 보관한다. */
final class OrderNumbers implements AutoCloseable {
    static final int LIMIT = Order.ID_CAPACITY;

    static final class Exhausted extends Exception {
        @Serial
        private static final long serialVersionUID = 1L;
    }

    record Slot(String token, String id, boolean fresh) {}

    private final MVStore store;
    private final Map<String, Integer> assigned;
    private final Map<String, Integer> pending;
    private final Map<String, Slot> confirmed = new ConcurrentHashMap<>();
    private final BitSet used = new BitSet(LIMIT);
    private final Set<String> untracked = new HashSet<>();
    private final Object writer = new Object();
    private final AtomicLong changed = new AtomicLong();
    private volatile long saved;
    private int next;

    OrderNumbers(Path directory, OrderRepository orders) throws SQLException, IOException {
        Files.createDirectories(directory);
        String scope = Receipt.of("numbers", orders.applicantKey(), "");
        store = new MVStore.Builder()
                .fileName(directory.resolve(scope + ".mv.db").toString())
                .autoCommitDisabled()
                .open();
        try {
            assigned = store.openMap("lines");
            pending = store.openMap("pending");
            for (int n : assigned.values()) {
                used.set(n);
            }
            orders.forEachNumber(this::markExisting);
        } catch (SQLException | RuntimeException failure) {
            store.closeImmediately();
            throw failure;
        }
    }

    static String token(String key, ParsedOrders.Line line) {
        return token(key, line.userId(), line.itemId());
    }

    private static String token(String key, String userId, String itemId) {
        return Receipt.of("line", key, userId + "\0" + itemId);
    }

    private void markExisting(String orderId, String userId, String itemId) {
        if (!Order.ID.matcher(orderId).matches()) {
            return;
        }
        int n = index(orderId);
        if (userId != null && itemId != null) {
            // 구버전에서 키를 생략한 주문도 새 키와 안전하게 대조할 수 없다.
            String pair = token("", userId, itemId);
            if (!used.get(n) || Integer.valueOf(n).equals(assigned.get(pair))) {
                untracked.add(pair);
            }
        }
        used.set(n);
    }

    boolean hasUntrackedOrders() {
        return !untracked.isEmpty();
    }

    boolean missingHistory(ParsedOrders.Line line, String token) {
        return untracked.contains(token("", line)) && !assigned.containsKey(token);
    }

    String assignedId(String token) {
        Integer n = assigned.get(token);
        return n == null ? null : id(n);
    }

    // 미확정 예약이 남아 있을 때만 교체한다. 구버전의 번호는 보수적으로 유지한다.
    boolean isPending(Slot slot) {
        return Integer.valueOf(index(slot.id())).equals(pending.get(slot.token()));
    }

    void confirm(Slot slot) {
        if (confirmed.containsKey(slot.token())) {
            return;
        }
        if (pending.remove(slot.token(), index(slot.id()))) {
            saveThrough(changed.incrementAndGet());
        }
        confirmed.putIfAbsent(slot.token(), slot.fresh() ? new Slot(slot.token(), slot.id(), false) : slot);
    }

    // 한 상품이라도 저장 여부가 불명확하면 요청 전체를 예약 단계에서 다시 확인한다.
    List<Slot> confirmedSlots(List<String> tokens) {
        var slots = new ArrayList<Slot>(tokens.size());
        for (String token : tokens) {
            var slot = confirmed.get(token);
            if (slot == null) {
                return List.of();
            }
            slots.add(slot);
        }
        return slots;
    }

    private static int index(String id) {
        return (id.charAt(0) - 'A') * 1000 + Integer.parseInt(id, 1, 4, 10);
    }

    private static String id(int n) {
        return (char) ('A' + n / 1000) + Integer.toString(1000 + n % 1000).substring(1);
    }

    // 요청 안에서 중복된 고객·상품은 파서가 미리 거절한다.
    List<Slot> reserve(List<String> tokens) throws Exhausted {
        var result = new ArrayList<Slot>(tokens.size());
        long version;
        synchronized (this) {
            int available = LIMIT - used.cardinality();
            // 남은 번호가 충분하면 예약 여부를 두 번 조회할 필요가 없다.
            if (tokens.size() > available) {
                long required = tokens.stream()
                        .filter(token -> !assigned.containsKey(token))
                        .count();
                if (required > available) {
                    throw new Exhausted();
                }
            }
            boolean allocated = false;
            for (var token : tokens) {
                Integer n = assigned.get(token);
                if (n == null) {
                    allocated = true;
                    result.add(new Slot(token, id(allocate(token)), true));
                } else {
                    result.add(new Slot(token, id(n), false));
                }
            }
            version = allocated ? changed.incrementAndGet() : changed.get();
        }
        saveThrough(version);
        return result;
    }

    // 시작 이후 다른 작성자가 같은 번호로 먼저 커밋한 경우에만 호출한다.
    Slot replace(String token) throws Exhausted {
        int n;
        long version;
        synchronized (this) {
            if (used.nextClearBit(next) >= LIMIT) {
                pending.remove(token);
                assigned.remove(token);
                n = -1;
            } else {
                n = allocate(token);
            }
            version = changed.incrementAndGet();
        }
        saveThrough(version);
        if (n < 0) {
            throw new Exhausted();
        }
        return new Slot(token, id(n), true);
    }

    // DB가 명확히 거절했거나 INSERT를 시도하지 않은 새 예약만 반환한다.
    void release(List<Slot> slots) {
        long version;
        synchronized (this) {
            boolean released = false;
            for (Slot slot : slots) {
                if (!slot.fresh()) {
                    continue;
                }
                int n = index(slot.id());
                if (assigned.remove(slot.token(), n)) {
                    pending.remove(slot.token());
                    used.clear(n);
                    next = Math.min(next, n);
                    released = true;
                }
            }
            if (!released) {
                return;
            }
            version = changed.incrementAndGet();
        }
        saveThrough(version);
    }

    private int allocate(String token) {
        int n = used.nextClearBit(next);
        used.set(n);
        next = n + 1;
        pending.put(token, n);
        assigned.put(token, n);
        return n;
    }

    // 앞선 디스크 쓰기 동안 들어온 예약은 함께 저장한다. 자기 예약까지 저장돼야 INSERT할 수 있다.
    private void saveThrough(long version) {
        if (saved >= version) {
            return;
        }
        synchronized (writer) {
            if (saved >= version) {
                return;
            }
            long through = changed.get();
            store.commit();
            store.sync();
            saved = through;
        }
    }

    @Override
    public void close() {
        synchronized (writer) {
            store.close();
        }
    }
}
