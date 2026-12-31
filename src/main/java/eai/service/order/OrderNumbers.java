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
import java.util.List;
import java.util.Map;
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
    private final Map<String, String> requests;
    private final Map<String, Integer> legacy;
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
            legacy = store.openMap("lines");
            requests = store.openMap("requests");
            assigned = store.openMap("positions");
            for (int n : legacy.values()) {
                used.set(n);
            }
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

    private void markExisting(String orderId) {
        if (Order.ID.matcher(orderId).matches()) {
            used.set(index(orderId));
        }
    }

    boolean matches(String request, String fingerprint) throws OrderService.RequestConflict {
        String previous = requests.get(request);
        if (previous == null) {
            return false;
        }
        if (!previous.equals(fingerprint)) {
            throw new OrderService.RequestConflict();
        }
        return true;
    }

    // 구버전의 상품별 기록은 원래 파일 전체와 대조할 수 없다.
    void checkLegacy(String key, ParsedOrders input) throws OrderService.RequestConflict {
        if (legacy.isEmpty()) {
            return;
        }
        for (var line : input.lines()) {
            if (legacy.containsKey(Receipt.of("line", key, line.userId() + "\0" + line.itemId()))) {
                throw new OrderService.RequestConflict();
            }
        }
    }

    String assignedId(String token) {
        Integer n = assigned.get(token);
        return n == null ? null : id(n);
    }

    // 미확정 예약이 남아 있을 때만 교체한다. 구버전의 번호는 보수적으로 유지한다.
    boolean isPending(Slot slot) {
        return Integer.valueOf(index(slot.id())).equals(pending.get(slot.token()));
    }

    // DB 커밋 후 한 요청의 번호를 함께 확정한다.
    void confirm(List<Slot> slots) {
        boolean updated = false;
        for (var slot : slots) {
            if (pending.remove(slot.token(), index(slot.id()))) {
                updated = true;
            }
        }
        if (updated) {
            saveThrough(changed.incrementAndGet());
        }
        for (var slot : slots) {
            confirmed.putIfAbsent(slot.token(), slot.fresh() ? new Slot(slot.token(), slot.id(), false) : slot);
        }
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

    List<Slot> reserve(String request, String fingerprint, List<String> tokens)
            throws Exhausted, OrderService.RequestConflict {
        var result = new ArrayList<Slot>(tokens.size());
        long version;
        synchronized (this) {
            // 대기 중에 다른 요청이 먼저 같은 키를 썼을 수 있다.
            boolean known = matches(request, fingerprint);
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
            // 번호가 충분할 때만 요청을 등록하고 첫 INSERT 전에 번호와 함께 저장한다.
            if (!known && !tokens.isEmpty()) {
                requests.put(request, fingerprint);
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

    void release(List<Slot> slots) {
        release(slots, false);
    }

    // 재시작 후의 미확정 번호는 DB에 없고 이번 INSERT도 롤백된 경우에만 돌려준다.
    void releaseRolledBack(List<Slot> slots) {
        release(slots, true);
    }

    private void release(List<Slot> slots, boolean rolledBack) {
        long version;
        synchronized (this) {
            boolean released = false;
            for (Slot slot : slots) {
                if (!slot.fresh() && !(rolledBack && isPending(slot))) {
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
