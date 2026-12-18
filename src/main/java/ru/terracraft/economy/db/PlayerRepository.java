package ru.terracraft.economy.db;

import org.bukkit.plugin.Plugin;
import ru.terracraft.economy.config.PluginConfig;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/**
 * Слой доступа к БД.
 * <p>Все <b>записи</b> выполняются одним потоком ({@code writeExecutor}) — это гарантирует,
 * что для одного и того же аккаунта операции применяются в порядке постановки в очередь
 * (раньше пул из 4 потоков мог записать старый баланс после нового).
 * <p>Все запросы <b>чтения</b> идут через отдельный пул ({@code readExecutor}).
 * <p>Операции записи идемпотентны по {@code operation_id}: повтор после неопределённого
 * результата коммита не создаёт дублей в {@code pending_payments}/{@code transactions}.
 */
public class PlayerRepository {

    private static final String UPSERT_PLAYER_BALANCE = """
            INSERT INTO players (uuid, balance, updated_at)
            VALUES (?, ?, CURRENT_TIMESTAMP)
            ON DUPLICATE KEY UPDATE balance = VALUES(balance), updated_at = CURRENT_TIMESTAMP
            """;

    private static final String INSERT_TX = """
            INSERT IGNORE INTO transactions
                (operation_id, actor_uuid, from_uuid, to_uuid, amount, balance_after, type)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String INSERT_PENDING = """
            INSERT IGNORE INTO pending_payments (operation_id, recipient_uuid, sender_uuid, amount)
            VALUES (?, ?, ?, ?)
            """;

    private final Plugin plugin;
    private final DatabaseProvider db;
    private final PluginConfig config;
    private final ThreadPoolExecutor writeExecutor;
    private final ThreadPoolExecutor readExecutor;
    private final AtomicLong droppedTasks = new AtomicLong();

    public PlayerRepository(Plugin plugin, DatabaseProvider db, PluginConfig config) {
        this.plugin = plugin;
        this.db = db;
        this.config = config;

        int queueCapacity = Math.max(256, config.database.writeQueueCapacity);
        ThreadFactory writeFactory = namedFactory("economy-db-write");
        this.writeExecutor = new ThreadPoolExecutor(
                1, 1,
                0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                writeFactory,
                new ThreadPoolExecutor.AbortPolicy());

        int readThreads = Math.max(1, config.database.readThreads);
        ThreadFactory readFactory = namedFactory("economy-db-read");
        this.readExecutor = new ThreadPoolExecutor(
                readThreads, readThreads,
                30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(2048),
                readFactory,
                new ThreadPoolExecutor.AbortPolicy());
        this.readExecutor.allowCoreThreadTimeOut(true);
    }

    private ThreadFactory namedFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    // ============ Retry на transient SQL ============

    private <T> T withRetry(String opName, Callable<T> op) {
        int maxAttempts = Math.max(1, config.database.retryMaxAttempts);
        long baseDelay = Math.max(10L, config.database.retryBaseDelayMs);

        SQLException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return op.call();
            } catch (SQLException e) {
                if (!isTransient(e) || attempt == maxAttempts) {
                    throw new IllegalStateException(opName + " failed after " + attempt + " attempts", e);
                }
                last = e;
                long delay = baseDelay * (long) Math.pow(3, attempt - 1);
                plugin.getLogger().warning(
                        "PlayerRepository.%s transient SQL (attempt %d/%d): %s — retry in %dms"
                                .formatted(opName, attempt, maxAttempts, e.getMessage(), delay));
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(opName + " interrupted", ie);
                }
            } catch (Exception e) {
                throw new IllegalStateException(opName + " failed", e);
            }
        }
        throw new IllegalStateException(opName + " failed", last);
    }

    private static boolean isTransient(SQLException e) {
        String state = e.getSQLState();
        if ("40001".equals(state)) return true;
        int code = e.getErrorCode();
        return code == 1205 || code == 1213;
    }

    // ============ Чтение ============

    public BigDecimal getBalanceOrNull(UUID uuid) {
        return withRetry("getBalanceOrNull", () -> {
            try (Connection c = db.getConnection();
                 PreparedStatement ps = c.prepareStatement("SELECT balance FROM players WHERE uuid = ?")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getBigDecimal("balance");
                }
                return null;
            }
        });
    }

    public String getNameByUuid(UUID uuid) {
        try {
            return withRetry("getNameByUuid", () -> {
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "SELECT name FROM players WHERE uuid = ?")) {
                    ps.setString(1, uuid.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            String name = rs.getString("name");
                            return name != null ? name : "Unknown";
                        }
                    }
                }
                return "Unknown";
            });
        } catch (RuntimeException e) {
            log("getNameByUuid", e);
            return "Unknown";
        }
    }

    public List<TopEntry> getTopBalances(int limit) {
        int safeLimit = Math.clamp(limit, 1, 100);
        try {
            return withRetry("getTopBalances", () -> {
                List<TopEntry> result = new ArrayList<>();
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "SELECT name, balance FROM players ORDER BY balance DESC, uuid ASC LIMIT ?")) {
                    ps.setInt(1, safeLimit);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String name = rs.getString("name");
                            result.add(new TopEntry(name != null ? name : "Unknown", rs.getBigDecimal("balance")));
                        }
                    }
                }
                return List.copyOf(result);
            });
        } catch (RuntimeException e) {
            log("getTopBalances", e);
            return List.of();
        }
    }

    public List<PendingPayment> getPendingPayments(UUID recipient) {
        try {
            return withRetry("getPendingPayments", () -> {
                List<PendingPayment> result = new ArrayList<>();
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "SELECT id, sender_uuid, amount FROM pending_payments " +
                                     "WHERE recipient_uuid = ? ORDER BY created_at ASC, id ASC")) {
                    ps.setString(1, recipient.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            result.add(new PendingPayment(
                                    rs.getLong("id"),
                                    UUID.fromString(rs.getString("sender_uuid")),
                                    rs.getBigDecimal("amount")));
                        }
                    }
                }
                return List.copyOf(result);
            });
        } catch (RuntimeException e) {
            log("getPendingPayments", e);
            return List.of();
        }
    }

    public UUID getUuidByName(String name) {
        if (name == null || name.isBlank()) return null;
        try {
            return withRetry("getUuidByName", () -> {
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "SELECT uuid FROM players WHERE name = ? ORDER BY updated_at DESC LIMIT 1")) {
                    ps.setString(1, name);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            try {
                                return UUID.fromString(rs.getString("uuid"));
                            } catch (IllegalArgumentException ignored) {
                                return null;
                            }
                        }
                    }
                }
                return null;
            });
        } catch (RuntimeException e) {
            log("getUuidByName", e);
            return null;
        }
    }

    public boolean deleteAccount(UUID uuid) {
        try {
            return withRetry("deleteAccount", () -> {
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "DELETE FROM players WHERE uuid = ?")) {
                    ps.setString(1, uuid.toString());
                    return ps.executeUpdate() > 0;
                }
            });
        } catch (RuntimeException e) {
            log("deleteAccount", e);
            return false;
        }
    }

    // ============ Запись (синхронно, только из writeExecutor) ============

    /** Создаёт строку игрока, если её нет; существующий баланс не перезаписывается. */
    public void createIfAbsent(UUID uuid, String name, BigDecimal startingBalance) {
        String sql = """
                INSERT INTO players (uuid, name, balance)
                VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE name = VALUES(name)
                """;
        withRetry("createIfAbsent", () -> {
            try (Connection c = db.getConnection();
                 PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, name);
                ps.setBigDecimal(3, startingBalance);
                ps.executeUpdate();
            }
            return null;
        });
    }

    public void updateName(UUID uuid, String name) {
        withRetry("updateName", () -> {
            try (Connection c = db.getConnection();
                 PreparedStatement ps = c.prepareStatement(
                         "UPDATE players SET name = ? WHERE uuid = ?")) {
                ps.setString(1, name);
                ps.setString(2, uuid.toString());
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Атомарно: upsert баланса + запись в {@code transactions} в одной транзакции.
     *
     * @param fromUuid для WITHDRAW/TAKE — сам игрок; для DEPOSIT/SET — {@code null}
     */
    public void persistBalanceChange(UUID uuid, BigDecimal newBalance,
                                     BigDecimal amount, String type, UUID actorUuid) {
        UUID opId = UUID.randomUUID();
        boolean outgoing = "WITHDRAW".equals(type) || "TAKE".equals(type)
                || type.startsWith("ADMIN_TAKE");
        withRetry("persistBalanceChange", () -> {
            try (Connection c = db.getConnection()) {
                inTransaction(c, () -> {
                    upsertBalance(c, uuid, newBalance);
                    insertTx(c, opId, actorUuid,
                            outgoing ? uuid : null,
                            outgoing ? null : uuid,
                            amount, newBalance, type);
                });
            }
            return null;
        });
    }

    /**
     * Офлайн-перевод одной транзакцией: списание у отправителя + pending-платёж
     * + аудит (WITHDRAW / TAX / PAY_QUEUED). Идемпотентно по {@code opId}.
     */
    public void persistOfflinePayment(UUID sender, BigDecimal senderBalance,
                                      UUID recipient, BigDecimal netAmount,
                                      BigDecimal debit, BigDecimal tax) {
        UUID opId = UUID.randomUUID();
        withRetry("persistOfflinePayment", () -> {
            try (Connection c = db.getConnection()) {
                inTransaction(c, () -> {
                    upsertBalance(c, sender, senderBalance);

                    try (PreparedStatement ps = c.prepareStatement(INSERT_PENDING)) {
                        ps.setString(1, opId.toString());
                        ps.setString(2, recipient.toString());
                        ps.setString(3, sender.toString());
                        ps.setBigDecimal(4, netAmount);
                        ps.executeUpdate();
                    }

                    insertTx(c, opId, null, sender, null, debit, senderBalance, "WITHDRAW");
                    if (tax != null && tax.signum() > 0) {
                        insertTx(c, opId, null, sender, null, tax, null, "TAX");
                    }
                    insertTx(c, opId, null, sender, recipient, netAmount, null, "PAY_QUEUED");
                });
            }
            return null;
        });
    }

    /**
     * Офлайн-платёж зачислен: обновление баланса + удаление pending-строк + аудит
     * в одной транзакции. Возвращает {@code true}, если транзакция закоммичена.
     */
    public boolean settlePendingPayments(UUID recipient, BigDecimal newBalance,
                                         BigDecimal credited, List<Long> ids) {
        if (ids.isEmpty()) return true;
        UUID opId = UUID.randomUUID();
        try {
            withRetry("settlePendingPayments", () -> {
                try (Connection c = db.getConnection()) {
                    inTransaction(c, () -> {
                        upsertBalance(c, recipient, newBalance);

                        var placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
                        try (PreparedStatement ps = c.prepareStatement(
                                "DELETE FROM pending_payments WHERE recipient_uuid = ? AND id IN (" + placeholders + ")")) {
                            ps.setString(1, recipient.toString());
                            int i = 2;
                            for (Long id : ids) ps.setLong(i++, id);
                            ps.executeUpdate();
                        }

                        insertTx(c, opId, null, null, recipient, credited, newBalance, "DEPOSIT");
                    });
                }
                return null;
            });
            return true;
        } catch (RuntimeException e) {
            log("settlePendingPayments", e);
            return false;
        }
    }

    public void persistTransfer(UUID from, BigDecimal fromBalance,
                                UUID to, BigDecimal toBalance,
                                BigDecimal debit, String type, BigDecimal tax) {
        UUID opId = UUID.randomUUID();
        withRetry("persistTransfer", () -> {
            try (Connection c = db.getConnection()) {
                inTransaction(c, () -> {
                    upsertBalance(c, from, fromBalance);
                    upsertBalance(c, to, toBalance);
                    insertTx(c, opId, null, from, to, debit, fromBalance, type);
                    if (tax != null && tax.signum() > 0) {
                        insertTx(c, opId, null, from, null, tax, null, "TAX");
                    }
                });
            }
            return null;
        });
    }

    public void logTransaction(UUID actor, UUID from, UUID to, BigDecimal amount, String type) {
        UUID opId = UUID.randomUUID();
        withRetry("logTransaction", () -> {
            try (Connection c = db.getConnection()) {
                insertTx(c, opId, actor, from, to, amount, null, type);
            }
            return null;
        });
    }

    private interface SqlRunnable {
        void run() throws SQLException;
    }

    private void inTransaction(Connection c, SqlRunnable body) throws SQLException {
        boolean oldAutoCommit = c.getAutoCommit();
        c.setAutoCommit(false);
        try {
            body.run();
            c.commit();
        } catch (SQLException e) {
            try {
                c.rollback();
            } catch (SQLException rollbackEx) {
                e.addSuppressed(rollbackEx);
            }
            throw e;
        } finally {
            try {
                c.setAutoCommit(oldAutoCommit);
            } catch (SQLException ignored) {
            }
        }
    }

    private void upsertBalance(Connection c, UUID uuid, BigDecimal balance) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(UPSERT_PLAYER_BALANCE)) {
            ps.setString(1, uuid.toString());
            ps.setBigDecimal(2, balance);
            ps.executeUpdate();
        }
    }

    private void insertTx(Connection c, UUID opId, UUID actor, UUID from, UUID to,
                          BigDecimal amount, BigDecimal balanceAfter, String type) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(INSERT_TX)) {
            ps.setString(1, opId.toString());
            ps.setString(2, actor != null ? actor.toString() : null);
            ps.setString(3, from != null ? from.toString() : null);
            ps.setString(4, to != null ? to.toString() : null);
            ps.setBigDecimal(5, amount);
            ps.setBigDecimal(6, balanceAfter);
            ps.setString(7, type);
            ps.executeUpdate();
        }
    }

    // ============ flushAll ============

    /**
     * Батч-запись балансов. Возвращает {@code true}, если всё применилось
     * (или snapshot пуст); {@code false} — при сбое БД (после retry).
     */
    public boolean flushAll(Map<UUID, BigDecimal> snapshot) {
        if (snapshot.isEmpty()) return true;
        final int chunk = 500;
        var entries = new ArrayList<>(snapshot.entrySet());
        entries.sort(Comparator.comparing(e -> e.getKey().toString()));

        try {
            withRetry("flushAll", () -> {
                try (Connection c = db.getConnection()) {
                    inTransaction(c, () -> {
                        for (int from = 0; from < entries.size(); from += chunk) {
                            int to = Math.min(from + chunk, entries.size());
                            upsertChunk(c, entries.subList(from, to));
                        }
                    });
                }
                return null;
            });
            return true;
        } catch (RuntimeException e) {
            log("flushAll", e);
            return false;
        }
    }

    private void upsertChunk(Connection c, List<Map.Entry<UUID, BigDecimal>> chunk) throws SQLException {
        var sb = new StringBuilder("INSERT INTO players (uuid, balance, updated_at) VALUES ");
        for (int i = 0; i < chunk.size(); i++) {
            sb.append(i == 0 ? "(?, ?, CURRENT_TIMESTAMP)" : ", (?, ?, CURRENT_TIMESTAMP)");
        }
        sb.append(" ON DUPLICATE KEY UPDATE balance = VALUES(balance), updated_at = CURRENT_TIMESTAMP");

        try (PreparedStatement ps = c.prepareStatement(sb.toString())) {
            int idx = 1;
            for (var e : chunk) {
                ps.setString(idx++, e.getKey().toString());
                ps.setBigDecimal(idx++, e.getValue());
            }
            ps.executeUpdate();
        }
    }

    // ============ Очистки ============

    public int deleteOrphanedPendingPayments(int maxAgeDays) {
        int safeDays = Math.max(1, maxAgeDays);
        Timestamp cutoff = new Timestamp(System.currentTimeMillis() - safeDays * 86_400_000L);
        try {
            return withRetry("deleteOrphanedPendingPayments", () -> {
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "DELETE FROM pending_payments WHERE created_at < ?")) {
                    ps.setTimestamp(1, cutoff);
                    return ps.executeUpdate();
                }
            });
        } catch (RuntimeException e) {
            log("deleteOrphanedPendingPayments", e);
            return 0;
        }
    }

    public int deleteInactiveAccounts(int days) {
        int safeDays = Math.max(1, days);
        Timestamp cutoff = new Timestamp(System.currentTimeMillis() - safeDays * 86_400_000L);
        try {
            return withRetry("deleteInactiveAccounts", () -> {
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "DELETE FROM players WHERE balance = 0 AND updated_at < ?")) {
                    ps.setTimestamp(1, cutoff);
                    return ps.executeUpdate();
                }
            });
        } catch (RuntimeException e) {
            log("deleteInactiveAccounts", e);
            return 0;
        }
    }

    /** Удаляет до 10000 старых записей аудита за один запуск (защита от роста таблицы). */
    public int pruneTransactions(int retentionDays) {
        if (retentionDays <= 0) return 0;
        Timestamp cutoff = new Timestamp(System.currentTimeMillis() - retentionDays * 86_400_000L);
        try {
            return withRetry("pruneTransactions", () -> {
                try (Connection c = db.getConnection();
                     PreparedStatement ps = c.prepareStatement(
                             "DELETE FROM transactions WHERE created_at < ? LIMIT 10000")) {
                    ps.setTimestamp(1, cutoff);
                    return ps.executeUpdate();
                }
            });
        } catch (RuntimeException e) {
            log("pruneTransactions", e);
            return 0;
        }
    }

    // ============ Асинхронные обёртки ============

    private void enqueueWrite(String opName, Runnable task) {
        try {
            writeExecutor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log(opName, e);
                }
            });
        } catch (RejectedExecutionException ex) {
            long total = droppedTasks.incrementAndGet();
            plugin.getLogger().warning(
                    "Очередь записи economy-db переполнена, задача '%s' отброшена (всего отброшено: %d). "
                            .formatted(opName, total)
                            + "Балансы будут сохранены автосейвом; проверьте нагрузку на БД/интервал автосейва.");
        }
    }

    public void createIfAbsentAsync(UUID uuid, String name, BigDecimal startingBalance) {
        enqueueWrite("createIfAbsent", () -> createIfAbsent(uuid, name, startingBalance));
    }

    public void updateNameAsync(UUID uuid, String name) {
        enqueueWrite("updateName", () -> updateName(uuid, name));
    }

    public void persistBalanceChangeAsync(UUID uuid, BigDecimal newBalance,
                                          BigDecimal amount, String type, UUID actorUuid) {
        enqueueWrite("persistBalanceChange",
                () -> persistBalanceChange(uuid, newBalance, amount, type, actorUuid));
    }

    public void persistTransferAsync(UUID from, BigDecimal fromBalance,
                                     UUID to, BigDecimal toBalance,
                                     BigDecimal debit, String type, BigDecimal tax) {
        enqueueWrite("persistTransfer",
                () -> persistTransfer(from, fromBalance, to, toBalance, debit, type, tax));
    }

    public CompletableFuture<Boolean> persistOfflinePaymentAsync(UUID sender, BigDecimal senderBalance,
                                                                 UUID recipient, BigDecimal netAmount,
                                                                 BigDecimal debit, BigDecimal tax) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    persistOfflinePayment(sender, senderBalance, recipient, netAmount, debit, tax);
                    return true;
                } catch (RuntimeException e) {
                    log("persistOfflinePayment", e);
                    return false;
                }
            }, writeExecutor);
        } catch (RejectedExecutionException ex) {
            logFuture("persistOfflinePaymentAsync", ex);
            return CompletableFuture.completedFuture(false);
        }
    }

    public void logTransactionAsync(UUID actor, UUID from, UUID to, BigDecimal amount, String type) {
        enqueueWrite("logTransaction", () -> logTransaction(actor, from, to, amount, type));
    }

    private <T> CompletableFuture<T> supplyRead(String opName, java.util.function.Supplier<T> supplier, T fallback) {
        try {
            return CompletableFuture.supplyAsync(supplier, readExecutor)
                    .exceptionally(ex -> {
                        logFuture(opName, ex);
                        return fallback;
                    });
        } catch (RejectedExecutionException ex) {
            logFuture(opName, ex);
            return CompletableFuture.completedFuture(fallback);
        }
    }

    /**
     * Батч-запись через очередь записи: гарантирует, что flush выполнится
     * после всех ранее поставленных в очередь изменений.
     */
    public CompletableFuture<Boolean> flushAllAsync(Map<UUID, BigDecimal> snapshot) {
        if (snapshot.isEmpty()) return CompletableFuture.completedFuture(true);
        try {
            return CompletableFuture.supplyAsync(() -> flushAll(snapshot), writeExecutor);
        } catch (RejectedExecutionException ex) {
            logFuture("flushAllAsync", ex);
            return CompletableFuture.completedFuture(false);
        }
    }

    public CompletableFuture<Boolean> settlePendingPaymentsAsync(UUID recipient, BigDecimal newBalance,
                                                               BigDecimal credited, List<Long> ids) {
        if (ids.isEmpty()) return CompletableFuture.completedFuture(true);
        try {
            return CompletableFuture.supplyAsync(
                    () -> settlePendingPayments(recipient, newBalance, credited, ids), writeExecutor);
        } catch (RejectedExecutionException ex) {
            logFuture("settlePendingPaymentsAsync", ex);
            return CompletableFuture.completedFuture(false);
        }
    }

    public CompletableFuture<BigDecimal> getBalanceOrNullAsync(UUID uuid) {
        return CompletableFuture.supplyAsync(() -> getBalanceOrNull(uuid), readExecutor)
                .exceptionally(ex -> {
                    logFuture("getBalanceOrNullAsync", ex);
                    throw new java.util.concurrent.CompletionException(ex);
                });
    }

    public CompletableFuture<List<PendingPayment>> getPendingPaymentsAsync(UUID recipient) {
        return supplyRead("getPendingPaymentsAsync", () -> getPendingPayments(recipient), List.of());
    }

    public CompletableFuture<String> getNameByUuidAsync(UUID uuid) {
        return supplyRead("getNameByUuidAsync", () -> getNameByUuid(uuid), "Unknown");
    }

    public CompletableFuture<List<TopEntry>> getTopBalancesAsync(int limit) {
        return supplyRead("getTopBalancesAsync", () -> getTopBalances(limit), List.of());
    }

    public CompletableFuture<Integer> deleteInactiveAccountsAsync(int days) {
        try {
            return CompletableFuture.supplyAsync(() -> deleteInactiveAccounts(days), writeExecutor);
        } catch (RejectedExecutionException ex) {
            logFuture("deleteInactiveAccountsAsync", ex);
            return CompletableFuture.completedFuture(0);
        }
    }

    public CompletableFuture<Integer> deleteOrphanedPendingPaymentsAsync(int maxAgeDays) {
        try {
            return CompletableFuture.supplyAsync(() -> deleteOrphanedPendingPayments(maxAgeDays), writeExecutor);
        } catch (RejectedExecutionException ex) {
            logFuture("deleteOrphanedPendingPaymentsAsync", ex);
            return CompletableFuture.completedFuture(0);
        }
    }

    public CompletableFuture<Integer> pruneTransactionsAsync(int retentionDays) {
        if (retentionDays <= 0) return CompletableFuture.completedFuture(0);
        try {
            return CompletableFuture.supplyAsync(() -> pruneTransactions(retentionDays), writeExecutor);
        } catch (RejectedExecutionException ex) {
            logFuture("pruneTransactionsAsync", ex);
            return CompletableFuture.completedFuture(0);
        }
    }

    public void shutdown() {
        writeExecutor.shutdown();
        try {
            if (!writeExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                writeExecutor.shutdownNow();
                if (!writeExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    plugin.getLogger().warning(
                            "PlayerRepository: часть задач записи не завершилась за отведённое время.");
                }
            }
        } catch (InterruptedException e) {
            writeExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        readExecutor.shutdownNow();
        if (droppedTasks.get() > 0) {
            plugin.getLogger().warning(
                    "PlayerRepository: за время работы отброшено задач из-за переполнения очереди: "
                            + droppedTasks.get());
        }
    }

    private void log(String method, RuntimeException e) {
        plugin.getLogger().log(Level.WARNING,
                "PlayerRepository.%s(): %s".formatted(method, e.getMessage()), e);
    }

    private void logFuture(String method, Throwable ex) {
        Throwable cause = (ex instanceof java.util.concurrent.CompletionException && ex.getCause() != null)
                ? ex.getCause() : ex;
        plugin.getLogger().log(Level.WARNING,
                "PlayerRepository.%s() async failed: %s".formatted(method, cause.getMessage()), cause);
    }

    public record PendingPayment(long id, UUID senderUuid, BigDecimal amount) {}

    public record TopEntry(String name, BigDecimal balance) {}
}
