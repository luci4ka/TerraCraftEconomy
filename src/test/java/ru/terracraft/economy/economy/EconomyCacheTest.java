package ru.terracraft.economy.economy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ru.terracraft.economy.config.PluginConfig;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EconomyCacheTest {

    private PluginConfig config;
    private EconomyCache cache;

    @BeforeEach
    void setUp() {
        config = new PluginConfig();
        config.economy.fractionalDigits = 2;
        config.economy.maxBalance = new BigDecimal("100.00");
        config.economy.cacheMaxEntries = 1_000;
        cache = new EconomyCache(config);
    }

    private static BigDecimal bd(String s) {
        return new BigDecimal(s);
    }

    @Test
    void transferMovesMoney() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        cache.load(a, bd("70.00"));
        cache.load(b, bd("50.00"));

        var result = cache.transferIfPossible(a, b, bd("30.00"), bd("30.00"));

        assertInstanceOf(EconomyCache.TransferResult.Success.class, result);
        assertEquals(bd("40.00"), cache.getBalance(a));
        assertEquals(bd("80.00"), cache.getBalance(b));
    }

    @Test
    void transferFailsOnInsufficientFundsAndLeavesBalancesUntouched() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        cache.load(a, bd("10.00"));
        cache.load(b, bd("5.00"));

        var result = cache.transferIfPossible(a, b, bd("20.00"), bd("20.00"));

        assertInstanceOf(EconomyCache.TransferResult.Insufficient.class, result);
        assertEquals(bd("10.00"), cache.getBalance(a));
        assertEquals(bd("5.00"), cache.getBalance(b));
    }

    @Test
    void transferFailsOnTargetOverflowWithoutDebitingSource() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        cache.load(a, bd("50.00"));
        cache.load(b, bd("90.00"));

        var result = cache.transferIfPossible(a, b, bd("20.00"), bd("20.00"));

        assertInstanceOf(EconomyCache.TransferResult.Overflow.class, result);
        assertEquals(bd("50.00"), cache.getBalance(a));
        assertEquals(bd("90.00"), cache.getBalance(b));
    }

    @Test
    void depositCappedSplitsCreditedAndOverflow() {
        UUID a = UUID.randomUUID();
        cache.load(a, bd("90.00"));

        var result = cache.depositCapped(a, bd("20.00"));

        assertEquals(bd("100.00"), result.newBalance());
        assertEquals(bd("10.00"), result.credited());
        assertEquals(bd("10.00"), result.overflow());
        assertEquals(bd("100.00"), cache.getBalance(a));
    }

    @Test
    void tryDepositIsAllOrNothing() {
        UUID a = UUID.randomUUID();
        cache.load(a, bd("95.00"));

        assertTrue(cache.tryDeposit(a, bd("10.00")).isEmpty());
        assertEquals(bd("95.00"), cache.getBalance(a));

        assertTrue(cache.tryDeposit(a, bd("5.00")).isPresent());
        assertEquals(bd("100.00"), cache.getBalance(a));
    }

    @Test
    void dirtyVersionPreventsClearingNewerWrite() {
        UUID a = UUID.randomUUID();
        cache.createAccount(a, bd("0.00"));

        var snapshot = cache.snapshotDirty();
        assertTrue(snapshot.balances().containsKey(a));

        // Новая запись после снимка — версия меняется.
        cache.depositCapped(a, bd("10.00"));

        // Снятие dirty по старому снимку не должно затронуть новую запись.
        cache.clearDirty(snapshot);
        assertTrue(cache.isDirty(a));
        assertEquals(bd("10.00"), cache.snapshotDirty().balances().get(a));

        var fresh = cache.snapshotDirty();
        cache.clearDirty(fresh);
        assertFalse(cache.isDirty(a));
        assertTrue(cache.snapshotDirty().isEmpty());
    }

    @Test
    void loadDoesNotMarkDirty() {
        UUID a = UUID.randomUUID();
        cache.load(a, bd("42.00"));
        assertFalse(cache.isDirty(a));
        assertTrue(cache.snapshotDirty().isEmpty());
    }

    @Test
    void evictIdleNeverRemovesDirtyEntries() {
        UUID a = UUID.randomUUID();
        cache.createAccount(a, bd("10.00"));

        assertEquals(0, cache.evictIdle(0L, uuid -> false));
        assertTrue(cache.hasAccount(a));

        cache.clearDirty(cache.snapshotDirty());
        assertEquals(1, cache.evictIdle(0L, uuid -> false));
        assertFalse(cache.hasAccount(a));
    }

    @Test
    void evictIdleRespectsKeepAlive() {
        UUID a = UUID.randomUUID();
        cache.load(a, bd("10.00"));

        assertEquals(0, cache.evictIdle(0L, uuid -> true));
        assertTrue(cache.hasAccount(a));
        assertEquals(1, cache.evictIdle(0L, uuid -> false));
    }

    @Test
    void evictOverflowTrimsCacheButKeepsDirtyEntries() {
        config.economy.cacheMaxEntries = 1_000;
        for (int i = 0; i < 1_000; i++) {
            cache.load(UUID.randomUUID(), bd("1.00"));
        }
        // Добавляем 20 грязных записей сверх лимита.
        UUID[] dirtyUuids = new UUID[20];
        for (int i = 0; i < dirtyUuids.length; i++) {
            dirtyUuids[i] = UUID.randomUUID();
            cache.createAccount(dirtyUuids[i], bd("1.00"));
        }
        assertTrue(cache.size() > 1_000);

        cache.evictOverflow(uuid -> false);

        assertTrue(cache.size() <= 1_000, "cache size " + cache.size());
        for (UUID uuid : dirtyUuids) {
            assertTrue(cache.hasAccount(uuid), "dirty entry must survive eviction");
        }
    }

    @Test
    void compareAndSetRevertsOnlyMatchingValue() {
        UUID a = UUID.randomUUID();
        cache.load(a, bd("10.00"));

        assertTrue(cache.compareAndSet(a, bd("10.00"), bd("5.00")));
        assertEquals(bd("5.00"), cache.getBalance(a));

        assertFalse(cache.compareAndSet(a, bd("10.00"), bd("0.00")));
        assertEquals(bd("5.00"), cache.getBalance(a));
    }

    @Test
    void setClampsToMaxAndZero() {
        UUID a = UUID.randomUUID();
        assertEquals(bd("100.00"), cache.set(a, bd("500.00")));
        assertEquals(bd("0.00"), cache.set(a, bd("-5.00")));
    }
}
