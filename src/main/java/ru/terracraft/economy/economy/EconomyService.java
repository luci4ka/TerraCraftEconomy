package ru.terracraft.economy.economy;

import ru.terracraft.economy.config.PluginConfig;
import ru.terracraft.economy.db.PlayerRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

public class EconomyService {

    public enum TransferOutcome { SUCCESS, INSUFFICIENT, TARGET_OVERFLOW, SAME_ACCOUNT }

    private static final long PREFETCH_TTL_MS = 30_000L;

    private final EconomyCache cache;
    private final PlayerRepository repo;
    private final PluginConfig config;
    private final Logger logger;
    /** Троттлинг асинхронных предзагрузок баланса (PAPI-плейсхолдеры, офлайн-игроки). */
    private final ConcurrentHashMap<UUID, Long> prefetchRequested = new ConcurrentHashMap<>();

    public EconomyService(EconomyCache cache, PlayerRepository repo, PluginConfig config, Logger logger) {
        this.cache = cache;
        this.repo = repo;
        this.config = config;
        this.logger = logger;
    }

    public boolean hasAccount(UUID uuid) {
        return cache.hasAccount(uuid);
    }

    public BigDecimal getBalance(UUID uuid) {
        return cache.getBalance(uuid);
    }

    /**
     * Баланс для внешних API (Vault): если аккаунта нет в кэше (офлайн-игрок),
     * лениво читается из БД и кладётся в кэш. Блокирующий вызов — использовать
     * только из синхронного API (Vault), но не из PAPI/команд (там —
     * {@link #prefetchBalanceAsync}).
     */
    public BigDecimal getBalanceLoadingIfNeeded(UUID uuid) {
        if (uuid == null) return BigDecimal.ZERO;
        if (cache.hasAccount(uuid)) return cache.getBalance(uuid);
        try {
            BigDecimal loaded = repo.getBalanceOrNull(uuid);
            if (loaded != null) {
                cache.load(uuid, loaded);
                return cache.getBalance(uuid);
            }
        } catch (RuntimeException e) {
            logger.warning("Не удалось загрузить баланс " + uuid + " из БД: " + e.getMessage());
        }
        return BigDecimal.ZERO;
    }

    /** То же, но возвращает только факт существования аккаунта (с ленивой загрузкой из БД). */
    public boolean hasAccountLoadingIfNeeded(UUID uuid) {
        if (uuid == null) return false;
        if (cache.hasAccount(uuid)) return true;
        try {
            BigDecimal loaded = repo.getBalanceOrNull(uuid);
            if (loaded != null) {
                cache.load(uuid, loaded);
                return true;
            }
        } catch (RuntimeException e) {
            logger.warning("Не удалось проверить аккаунт " + uuid + " в БД: " + e.getMessage());
        }
        return false;
    }

    /**
     * Неблокирующая предзагрузка баланса (для PAPI: голограммы/скорборды по офлайн-игрокам).
     * Не чаще раза в 30 секунд на UUID.
     */
    public void prefetchBalanceAsync(UUID uuid) {
        if (uuid == null || cache.hasAccount(uuid)) return;
        long now = System.currentTimeMillis();
        Long last = prefetchRequested.get(uuid);
        if (last != null && now - last < PREFETCH_TTL_MS) return;
        prefetchRequested.put(uuid, now);
        if (prefetchRequested.size() > 4096) {
            prefetchRequested.entrySet().removeIf(e -> now - e.getValue() > PREFETCH_TTL_MS);
        }
        repo.getBalanceOrNullAsync(uuid).thenAccept(balance -> {
            if (balance != null && !cache.hasAccount(uuid)) {
                cache.load(uuid, balance);
            }
        }).exceptionally(ex -> null);
    }

    /** Поиск UUID по нику в БД (для Vault String-методов, когда нет в usercache). */
    public UUID findUuidByName(String name) {
        return repo.getUuidByName(name);
    }

    /** Удаление аккаунта (Vault 2 deleteAccount). */
    public boolean deleteAccount(UUID uuid) {
        boolean removed = repo.deleteAccount(uuid);
        if (removed) {
            cache.remove(uuid);
        }
        return removed;
    }

    public void createAccount(UUID uuid, String name) {
        var starting = config.economy.giveStartingBalance
                ? config.economy.startingBalance
                : BigDecimal.ZERO;
        cache.createAccount(uuid, starting);
        // Идемпотентно: если строка в БД уже есть — баланс не перезаписывается.
        repo.createIfAbsentAsync(uuid, name, starting);
    }

    public void loadAccount(UUID uuid, BigDecimal balance) {
        cache.load(uuid, balance);
    }

    public BigDecimal deposit(UUID uuid, BigDecimal amount) {
        return depositAndReport(uuid, amount).newBalance();
    }

    /**
     * Зачисление с капом. Частичное зачисление с логом overflow.
     */
    public EconomyCache.DepositResult depositAndReport(UUID uuid, BigDecimal amount) {
        var scaled = scale(amount);
        var result = cache.depositCapped(uuid, scaled);

        repo.persistBalanceChangeAsync(uuid, result.newBalance(), result.credited(), "DEPOSIT", null);
        if (result.overflow().signum() > 0) {
            repo.logTransactionAsync(null, null, uuid, result.overflow(), "DEPOSIT_OVERFLOW");
        }
        return result;
    }

    /**
     * Атомарный депозит «всё или ничего». При превышении maxBalance
     * возвращает {@code false} и не меняет баланс.
     */
    public boolean depositAllOrNothing(UUID uuid, BigDecimal amount) {
        var scaled = scale(amount);
        var newBalance = cache.tryDeposit(uuid, scaled);
        if (newBalance.isEmpty()) {
            return false;
        }
        repo.persistBalanceChangeAsync(uuid, newBalance.get(), scaled, "DEPOSIT", null);
        return true;
    }

    /**
     * Списывает сумму. Возвращает новый баланс, либо {@code null}, если
     * списание невозможно (недостаточно средств или сумма {@code <= 0}).
     */
    public BigDecimal withdraw(UUID uuid, BigDecimal amount) {
        var scaled = scale(amount);
        if (scaled.signum() <= 0) {
            return null;
        }
        var newBalance = cache.withdrawIfEnough(uuid, scaled).orElse(null);
        if (newBalance == null) {
            return null;
        }
        repo.persistBalanceChangeAsync(uuid, newBalance, scaled, "WITHDRAW", null);
        return newBalance;
    }

    public BigDecimal set(UUID uuid, BigDecimal amount) {
        var scaled = scale(amount);
        var applied = cache.set(uuid, scaled);
        repo.persistBalanceChangeAsync(uuid, applied, applied, "SET", null);
        return applied;
    }

    public boolean transfer(UUID from, UUID to, BigDecimal amount) {
        var scaled = scale(amount);
        return doTransfer(from, to, scaled, scaled, "TRANSFER", BigDecimal.ZERO)
                == TransferOutcome.SUCCESS;
    }

    public boolean transferWithTax(UUID from, UUID to, BigDecimal amount, BigDecimal tax) {
        return transferWithTaxDetailed(from, to, amount, tax) == TransferOutcome.SUCCESS;
    }

    public TransferOutcome transferWithTaxDetailed(UUID from, UUID to,
                                                   BigDecimal amount, BigDecimal tax) {
        var scaled = scale(amount);
        var scaledTax = scale(tax);
        var net = scale(amount.subtract(scaledTax));
        if (net.signum() < 0) {
            return TransferOutcome.INSUFFICIENT;
        }
        return doTransfer(from, to, scaled, net, "PAY", scaledTax);
    }

    private TransferOutcome doTransfer(UUID from, UUID to, BigDecimal debit, BigDecimal credit,
                                       String type, BigDecimal tax) {
        if (from.equals(to)) {
            return TransferOutcome.SAME_ACCOUNT;
        }

        return switch (cache.transferIfPossible(from, to, debit, credit)) {
            case EconomyCache.TransferResult.Success success -> {
                repo.persistTransferAsync(
                        from, success.newFromBalance(),
                        to, success.newToBalance(),
                        debit, type, tax);
                yield TransferOutcome.SUCCESS;
            }
            case EconomyCache.TransferResult.Insufficient ignored -> TransferOutcome.INSUFFICIENT;
            case EconomyCache.TransferResult.Overflow ignored -> TransferOutcome.TARGET_OVERFLOW;
            case EconomyCache.TransferResult.SameAccount ignored -> TransferOutcome.SAME_ACCOUNT;
        };
    }

    public boolean hasEnough(UUID uuid, BigDecimal amount) {
        return getBalanceLoadingIfNeeded(uuid).compareTo(scale(amount)) >= 0;
    }

    /**
     * Списание для офлайн-перевода: меняет только кэш. Запись в БД (баланс +
     * pending-платёж + аудит) выполняется одной транзакцией в
     * {@link #queueOfflinePayment}.
     */
    public BigDecimal withdrawForOfflinePayment(UUID uuid, BigDecimal amount) {
        var scaled = scale(amount);
        if (scaled.signum() <= 0) {
            return null;
        }
        return cache.withdrawIfEnough(uuid, scaled).orElse(null);
    }

    public static final UUID DEFAULT_TREASURY = new UUID(0L, 0L);
    public static final String TREASURY_NAME = "[Server]";

    /**
     * Зачисляет налог в казну сервера (если {@code pay.tax-to-server = true}).
     * Вызывать после успешного списания налога у отправителя — суммарный баланс сохраняется.
     */
    public void creditTaxToTreasury(BigDecimal tax) {
        if (tax == null || tax.signum() <= 0 || !config.pay.taxToServer) {
            return;
        }
        UUID treasury = resolveTreasuryUuid();
        if (!cache.hasAccount(treasury)) {
            cache.createAccount(treasury, BigDecimal.ZERO);
            repo.createIfAbsentAsync(treasury, TREASURY_NAME, BigDecimal.ZERO);
        }
        var result = cache.depositCapped(treasury, scale(tax));
        repo.persistBalanceChangeAsync(treasury, result.newBalance(), result.credited(), "TAX_INCOME", null);
    }

    private UUID resolveTreasuryUuid() {
        String raw = config.pay.taxAccountUuid;
        if (raw == null || raw.isBlank()) return DEFAULT_TREASURY;
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            return DEFAULT_TREASURY;
        }
    }

    /**
     * Офлайн-перевод: списание с отправителя уже выполнено в кэше атомарно
     * ({@link EconomyCache#withdrawIfEnough}); здесь — одна идемпотентная
     * DB-транзакция: баланс отправителя + pending-платёж + аудит.
     */
    public java.util.concurrent.CompletableFuture<Boolean> queueOfflinePayment(
            UUID sender, BigDecimal newSenderBalance,
            UUID recipient, BigDecimal amount,
            BigDecimal tax, BigDecimal netAmount) {
        return repo.persistOfflinePaymentAsync(sender, newSenderBalance, recipient, netAmount, amount, tax);
    }

    /** Откат списания в кэше, если офлайн-платёж не удалось записать в БД. */
    public boolean refundOfflinePayment(UUID sender, BigDecimal failedBalance, BigDecimal previousBalance) {
        return cache.compareAndSet(sender, failedBalance, previousBalance);
    }

    /**
     * Зачисляет pending-платежи в кэш (каждый — атомарно «всё или ничего»).
     * Платежи, не влезающие в {@code maxBalance}, остаются в pending до следующего входа.
     */
    public PendingCreditResult creditPending(UUID recipient, List<PlayerRepository.PendingPayment> pending) {
        BigDecimal oldBalance = cache.getBalance(recipient);
        BigDecimal newBalance = oldBalance;
        BigDecimal credited = BigDecimal.ZERO;
        List<PlayerRepository.PendingPayment> creditedList = new ArrayList<>();
        for (var p : pending) {
            var scaled = scale(p.amount());
            var res = cache.tryDeposit(recipient, scaled);
            if (res.isEmpty()) {
                break;
            }
            newBalance = res.get();
            credited = credited.add(scaled);
            creditedList.add(p);
        }
        return new PendingCreditResult(oldBalance, newBalance, credited, List.copyOf(creditedList));
    }

    /** Откат зачисления в кэш, если транзакция БД не удалась. */
    public boolean revertPendingCredit(UUID recipient, BigDecimal failedBalance, BigDecimal oldBalance) {
        return cache.compareAndSet(recipient, failedBalance, oldBalance);
    }

    /**
     * Инкрементальный снимок для автосейва: только изменённые, с версиями.
     * <b>НЕ очищает</b> dirty-set — вызывающий должен вызвать
     * {@link #clearDirty(EconomyCache.DirtySnapshot)} после успешного flush.
     */
    public EconomyCache.DirtySnapshot snapshotDirty() {
        return cache.snapshotDirty();
    }

    /** Снимает dirty-пометку только с записей, не изменённых после снимка. */
    public void clearDirty(EconomyCache.DirtySnapshot snapshot) {
        cache.clearDirty(snapshot);
    }

    public Map<UUID, BigDecimal> snapshotAll() {
        return cache.snapshot();
    }

    private BigDecimal scale(BigDecimal value) {
        return value.setScale(config.economy.fractionalDigits, RoundingMode.HALF_UP);
    }

    public record PendingCreditResult(BigDecimal oldBalance, BigDecimal newBalance,
                                      BigDecimal credited,
                                      List<PlayerRepository.PendingPayment> creditedPayments) {
        public boolean isEmpty() {
            return creditedPayments.isEmpty();
        }
    }
}
