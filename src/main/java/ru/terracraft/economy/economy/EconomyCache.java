package ru.terracraft.economy.economy;

import ru.terracraft.economy.config.PluginConfig;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Потокобезопасный in-memory кэш балансов.
 * <p>Инварианты:
 * <ul>
 *   <li>записи, помеченные dirty, никогда не вытесняются (ни по TTL, ни по лимиту размера) —
 *       иначе несохранённый баланс теряется;</li>
 *   <li>dirty-статус версионируется: {@link DirtySnapshot} фиксирует версию каждой записи,
 *       а {@link #clearDirty(DirtySnapshot)} снимает пометку только если после снимка
 *       запись не менялась (защита от гонки «snapshot → запись → clear»);</li>
 *   <li>эвикция никогда не выполняется в горячем пути {@code put()} — только фоновым
 *       обслуживанием ({@link #evictIdle}/{@link #evictOverflow}).</li>
 * </ul>
 */
public class EconomyCache {

    private static final int STRIPES = 64;

    /** Доля вытесняемых записей при переполнении лимита размера. */
    private static final double EVICT_RATIO = 0.10;

    private final PluginConfig config;
    private final Map<UUID, Entry> balances = new ConcurrentHashMap<>();
    /** UUID → версия последнего изменения (монотонная последовательность). */
    private final Map<UUID, Long> dirtyVersions = new ConcurrentHashMap<>();
    private final AtomicLong versionSeq = new AtomicLong();
    private final ReentrantLock[] locks = new ReentrantLock[STRIPES];
    /** Флаг «кэш превысил лимит» — читается фоновым обслуживанием. */
    private final AtomicBoolean overflowRequested = new AtomicBoolean(false);

    public EconomyCache(PluginConfig config) {
        this.config = config;
        for (int i = 0; i < STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    private ReentrantLock[] lockPair(UUID a, UUID b) {
        int ia = stripe(a);
        int ib = stripe(b);
        if (ia == ib) {
            return new ReentrantLock[]{ locks[ia] };
        }
        return ia < ib
                ? new ReentrantLock[]{ locks[ia], locks[ib] }
                : new ReentrantLock[]{ locks[ib], locks[ia] };
    }

    private int stripe(UUID uuid) {
        return Math.floorMod(uuid.hashCode(), STRIPES);
    }

    // ============ Чтение ============

    public boolean hasAccount(UUID uuid) {
        return balances.containsKey(uuid);
    }

    public BigDecimal getBalance(UUID uuid) {
        Entry e = balances.get(uuid);
        if (e == null) return BigDecimal.ZERO;
        e.lastAccess = System.currentTimeMillis();
        return e.value;
    }

    public boolean isDirty(UUID uuid) {
        return dirtyVersions.containsKey(uuid);
    }

    public int size() {
        return balances.size();
    }

    public boolean isOverflowRequested() {
        return overflowRequested.get();
    }

    // ============ Создание / загрузка ============

    public void createAccount(UUID uuid, BigDecimal starting) {
        var scaled = scale(starting);
        balances.putIfAbsent(uuid, new Entry(scaled));
        markDirty(uuid);
        checkCapacity();
    }

    /** Загрузка из БД не требует обратной записи — запись не помечается dirty. */
    public void load(UUID uuid, BigDecimal balance) {
        balances.put(uuid, new Entry(scale(balance)));
        checkCapacity();
    }

    // ============ Изменение баланса ============

    public Optional<BigDecimal> withdrawIfEnough(UUID uuid, BigDecimal amount) {
        var lock = locks[stripe(uuid)];
        lock.lock();
        try {
            var e = balances.get(uuid);
            var current = e == null ? BigDecimal.ZERO : e.value;
            if (current.compareTo(amount) < 0) {
                return Optional.empty();
            }
            var newBalance = scale(current.subtract(amount));
            put(uuid, newBalance);
            return Optional.of(newBalance);
        } finally {
            lock.unlock();
        }
    }

    public DepositResult depositCapped(UUID uuid, BigDecimal amount) {
        var lock = locks[stripe(uuid)];
        lock.lock();
        try {
            var e = balances.get(uuid);
            var current = e == null ? BigDecimal.ZERO : e.value;
            var raw = scale(current.add(amount));
            var max = maxBalance();

            BigDecimal newBalance;
            BigDecimal credited;
            if (raw.compareTo(max) > 0) {
                newBalance = max;
                credited = scale(max.subtract(current));
                if (credited.signum() < 0) credited = scale(BigDecimal.ZERO);
            } else {
                newBalance = raw;
                credited = scale(amount);
            }
            put(uuid, newBalance);
            var overflow = scale(amount.subtract(credited));
            return new DepositResult(newBalance, credited, overflow);
        } finally {
            lock.unlock();
        }
    }

    public boolean depositAllOrNothing(UUID uuid, BigDecimal amount) {
        return tryDeposit(uuid, amount).isPresent();
    }

    /** Атомарное зачисление «всё или ничего»; возвращает новый баланс либо {@code empty} при переполнении. */
    public Optional<BigDecimal> tryDeposit(UUID uuid, BigDecimal amount) {
        var lock = locks[stripe(uuid)];
        lock.lock();
        try {
            var e = balances.get(uuid);
            var current = e == null ? BigDecimal.ZERO : e.value;
            var raw = scale(current.add(amount));
            if (raw.compareTo(maxBalance()) > 0) {
                return Optional.empty();
            }
            put(uuid, raw);
            return Optional.of(raw);
        } finally {
            lock.unlock();
        }
    }

    public TransferResult transferIfPossible(UUID from, UUID to,
                                             BigDecimal debit, BigDecimal credit) {
        if (from.equals(to)) {
            return TransferResult.sameAccount();
        }

        var pair = lockPair(from, to);
        for (var l : pair) l.lock();
        try {
            var fromEntry = balances.get(from);
            var fromCurrent = fromEntry == null ? BigDecimal.ZERO : fromEntry.value;
            if (fromCurrent.compareTo(debit) < 0) {
                return TransferResult.insufficient(fromCurrent);
            }

            var toEntry = balances.get(to);
            var toCurrent = toEntry == null ? BigDecimal.ZERO : toEntry.value;
            var max = maxBalance();
            var toRaw = scale(toCurrent.add(credit));

            if (toRaw.compareTo(max) > 0) {
                return TransferResult.overflow(toCurrent);
            }

            var newFrom = scale(fromCurrent.subtract(debit));
            put(from, newFrom);
            put(to, toRaw);
            return TransferResult.success(newFrom, toRaw);
        } finally {
            for (int i = pair.length - 1; i >= 0; i--) pair[i].unlock();
        }
    }

    public BigDecimal set(UUID uuid, BigDecimal amount) {
        var lock = locks[stripe(uuid)];
        lock.lock();
        try {
            var capped = scale(amount);
            var max = maxBalance();
            if (capped.compareTo(max) > 0) capped = max;
            if (capped.signum() < 0) capped = scale(BigDecimal.ZERO);
            put(uuid, capped);
            return capped;
        } finally {
            lock.unlock();
        }
    }

    /** Удаляет запись из кэша (например, при удалении аккаунта из БД). */
    public void remove(UUID uuid) {
        var lock = locks[stripe(uuid)];
        lock.lock();
        try {
            balances.remove(uuid);
            dirtyVersions.remove(uuid);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Атомарно меняет значение только если текущее равно {@code expected}.
     * Используется для откатов (например, при сбое записи офлайн-платежа).
     */
    public boolean compareAndSet(UUID uuid, BigDecimal expected, BigDecimal newValue) {
        var lock = locks[stripe(uuid)];
        lock.lock();
        try {
            var e = balances.get(uuid);
            if (e == null || e.value.compareTo(expected) != 0) {
                return false;
            }
            put(uuid, scale(newValue));
            return true;
        } finally {
            lock.unlock();
        }
    }

    // ============ Снапшот / dirty ============

    /** Полный снимок — для {@code onDisable} и гарантированного flush. */
    public Map<UUID, BigDecimal> snapshot() {
        var out = new ConcurrentHashMap<UUID, BigDecimal>(balances.size());
        for (var e : balances.entrySet()) {
            out.put(e.getKey(), e.getValue().value);
        }
        return Map.copyOf(out);
    }

    /** Инкрементальный снимок: только изменённые, вместе с версиями на момент снимка. */
    public DirtySnapshot snapshotDirty() {
        if (dirtyVersions.isEmpty()) {
            return DirtySnapshot.EMPTY;
        }
        var values = new ConcurrentHashMap<UUID, BigDecimal>(dirtyVersions.size());
        var versions = new ConcurrentHashMap<UUID, Long>(dirtyVersions.size());
        for (var e : dirtyVersions.entrySet()) {
            UUID uuid = e.getKey();
            Long ver = e.getValue();
            if (ver == null) continue;
            Entry entry = balances.get(uuid);
            if (entry == null) continue;
            values.put(uuid, entry.value);
            versions.put(uuid, ver);
        }
        return new DirtySnapshot(Map.copyOf(values), Map.copyOf(versions));
    }

    /**
     * Снимает dirty-пометку только с тех UUID, чья версия не изменилась после снимка.
     */
    public void clearDirty(DirtySnapshot snapshot) {
        if (snapshot == null || snapshot.versions().isEmpty()) return;
        for (var e : snapshot.versions().entrySet()) {
            dirtyVersions.remove(e.getKey(), e.getValue());
        }
    }

    /** Снимает dirty-пометку с указанных UUID (для операций, уже записанных в БД). */
    public void clearDirty(Collection<UUID> uuids) {
        if (uuids == null || uuids.isEmpty()) return;
        uuids.forEach(dirtyVersions::remove);
    }

    // ============ Обслуживание (фоновый поток) ============

    /**
     * Удаляет чистые записи, к которым не обращались дольше {@code ttlMs}.
     * Записи с несохранёнными изменениями (dirty) не трогает.
     */
    public int evictIdle(long ttlMs, Predicate<UUID> keepAlive) {
        long cutoff = System.currentTimeMillis() - ttlMs;
        int removed = 0;
        for (var it = balances.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            UUID uuid = e.getKey();
            if (e.getValue().lastAccess > cutoff) continue;
            if (dirtyVersions.containsKey(uuid)) continue;
            if (keepAlive != null && keepAlive.test(uuid)) continue;
            if (removeIfCleanAndSame(uuid, e.getValue())) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Вытесняет самые давно неиспользуемые чистые записи, пока размер кэша
     * не опустится до {@code economy.cacheMaxEntries}. Вызывать из фонового потока.
     */
    public int evictOverflow(Predicate<UUID> keepAlive) {
        int maxEntries = Math.max(1_000, config.economy.cacheMaxEntries);
        int overflow = balances.size() - maxEntries;
        if (overflow <= 0) {
            overflowRequested.set(false);
            return 0;
        }
        int toRemove = Math.max(1, (int) Math.ceil(overflow * (1.0 + EVICT_RATIO)));

        // Max-heap размера toRemove: хранит toRemove записей с наименьшим lastAccess.
        var heap = new PriorityQueue<Map.Entry<UUID, Entry>>(
                toRemove + 1,
                Comparator.comparingLong((Map.Entry<UUID, Entry> e) -> e.getValue().lastAccess).reversed());

        for (var e : balances.entrySet()) {
            if (dirtyVersions.containsKey(e.getKey())) continue;
            if (keepAlive != null && keepAlive.test(e.getKey())) continue;
            if (heap.size() < toRemove) {
                heap.add(e);
            } else if (e.getValue().lastAccess < heap.peek().getValue().lastAccess) {
                heap.poll();
                heap.add(e);
            }
        }

        int removed = 0;
        while (!heap.isEmpty()) {
            var e = heap.poll();
            if (removeIfCleanAndSame(e.getKey(), e.getValue())) {
                removed++;
            }
        }
        if (balances.size() <= maxEntries) {
            overflowRequested.set(false);
        }
        return removed;
    }

    private boolean removeIfCleanAndSame(UUID uuid, Entry expected) {
        boolean[] removed = {false};
        balances.computeIfPresent(uuid, (k, cur) -> {
            if (cur != expected) return cur;
            if (dirtyVersions.containsKey(k)) return cur;
            removed[0] = true;
            return null;
        });
        return removed[0];
    }

    // ============ Внутреннее ============

    private void put(UUID uuid, BigDecimal value) {
        // Сначала помечаем dirty, затем обновляем значение: эвикция, увидев dirty-метку,
        // никогда не удалит запись, в которую прямо сейчас пишут.
        markDirty(uuid);
        Entry e = balances.get(uuid);
        if (e == null) {
            balances.put(uuid, new Entry(value));
        } else {
            e.value = value;
            e.lastAccess = System.currentTimeMillis();
        }
        checkCapacity();
    }

    private void markDirty(UUID uuid) {
        dirtyVersions.put(uuid, versionSeq.incrementAndGet());
    }

    private void checkCapacity() {
        if (balances.size() > config.economy.cacheMaxEntries) {
            overflowRequested.set(true);
        }
    }

    private BigDecimal maxBalance() {
        return scale(config.economy.maxBalance);
    }

    private BigDecimal scale(BigDecimal value) {
        return value.setScale(config.economy.fractionalDigits, RoundingMode.HALF_UP);
    }

    private static final class Entry {
        volatile BigDecimal value;
        volatile long lastAccess;
        Entry(BigDecimal value) {
            this.value = value;
            this.lastAccess = System.currentTimeMillis();
        }
    }

    public record DepositResult(BigDecimal newBalance, BigDecimal credited, BigDecimal overflow) {}

    /** Снимок dirty-записей: значения + версии на момент снимка. */
    public record DirtySnapshot(Map<UUID, BigDecimal> balances, Map<UUID, Long> versions) {
        public static final DirtySnapshot EMPTY = new DirtySnapshot(Map.of(), Map.of());

        public boolean isEmpty() {
            return balances.isEmpty();
        }
    }

    public sealed interface TransferResult
            permits TransferResult.Success, TransferResult.Insufficient,
            TransferResult.Overflow, TransferResult.SameAccount {

        record Success(BigDecimal newFromBalance, BigDecimal newToBalance) implements TransferResult {}
        record Insufficient(BigDecimal currentFromBalance) implements TransferResult {}
        record Overflow(BigDecimal currentToBalance) implements TransferResult {}
        record SameAccount() implements TransferResult {}

        static TransferResult success(BigDecimal from, BigDecimal to) { return new Success(from, to); }
        static TransferResult insufficient(BigDecimal current) { return new Insufficient(current); }
        static TransferResult overflow(BigDecimal current) { return new Overflow(current); }
        static TransferResult sameAccount() { return new SameAccount(); }
    }
}
