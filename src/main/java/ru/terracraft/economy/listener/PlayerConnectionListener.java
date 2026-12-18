package ru.terracraft.economy.listener;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import ru.terracraft.economy.TerrEconomyPlugin;
import ru.terracraft.economy.config.PluginConfig;
import ru.terracraft.economy.db.PlayerRepository;
import ru.terracraft.economy.economy.EconomyCache;
import ru.terracraft.economy.economy.EconomyService;
import ru.terracraft.economy.util.NotificationManager;
import ru.terracraft.economy.util.Schedulers;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public class PlayerConnectionListener implements Listener {

    private final TerrEconomyPlugin plugin;
    private final EconomyCache cache;
    private final PlayerRepository repo;
    private final PluginConfig config;
    private final EconomyService economyService;
    private final NotificationManager notifier;

    public PlayerConnectionListener(TerrEconomyPlugin plugin,
                                    EconomyCache cache,
                                    PlayerRepository repo,
                                    PluginConfig config,
                                    EconomyService economyService,
                                    NotificationManager notifier) {
        this.plugin = plugin;
        this.cache = cache;
        this.repo = repo;
        this.config = config;
        this.economyService = economyService;
        this.notifier = notifier;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        plugin.markOnline(player);

        repo.getBalanceOrNullAsync(uuid).thenAccept(balance ->
                Schedulers.runFor(plugin, player, () -> {
                    if (!player.isOnline()) return;

                    // TOCTOU: пока шло async-чтение, аккаунт мог быть создан
                    // другим путём (Vault, /eco, дубль join). Не перезаписываем кэш.
                    if (!cache.hasAccount(uuid)) {
                        if (balance == null) {
                            BigDecimal starting = config.economy.giveStartingBalance
                                    ? config.economy.startingBalance
                                    : BigDecimal.ZERO;
                            cache.createAccount(uuid, starting);
                            repo.createIfAbsentAsync(uuid, player.getName(), starting);
                        } else {
                            cache.load(uuid, balance);
                        }
                    }
                    repo.updateNameAsync(uuid, player.getName());

                    deliverPendingPayments(player);
                })
        ).exceptionally(ex -> {
            plugin.getSLF4JLogger().warn("Не удалось загрузить аккаунт для {}: {}",
                    player.getName(), ex.getMessage());
            return null;
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        // Баланс не пишем напрямую: кэш — источник истины, dirty-записи
        // сохраняются автосейвом (и гарантированно — в onDisable).
        plugin.markOffline(event.getPlayer().getUniqueId());
    }

    private void deliverPendingPayments(Player player) {
        UUID uuid = player.getUniqueId();

        repo.getPendingPaymentsAsync(uuid).thenCompose(pending -> {
            if (pending.isEmpty()) {
                return CompletableFuture.completedFuture((Void) null);
            }
            UUID lastSenderUuid = pending.getLast().senderUuid();
            return repo.getNameByUuidAsync(lastSenderUuid)
                    .thenAccept(lastSender -> Schedulers.runFor(plugin, player,
                            () -> settlePending(player, pending, lastSender)));
        }).exceptionally(ex -> {
            plugin.getSLF4JLogger().warn("Не удалось доставить офлайн-платежи для {}: {}",
                    player.getName(), ex.getMessage());
            return null;
        });
    }

    /**
     * Зачисление pending-платежей: сначала в кэш (атомарно, по одному платежу),
     * затем одной DB-транзакцией (баланс + удаление pending + аудит).
     * Платежи, не влезающие в maxBalance, остаются в pending до следующего входа.
     */
    private void settlePending(Player player, List<PlayerRepository.PendingPayment> pending, String lastSender) {
        if (!player.isOnline()) return;
        UUID uuid = player.getUniqueId();

        var credit = economyService.creditPending(uuid, pending);
        if (credit.isEmpty()) {
            plugin.getSLF4JLogger().info(
                    "Pending-платежи для {} не зачислены: превышен max balance (останутся в очереди).", uuid);
            return;
        }

        List<Long> ids = credit.creditedPayments().stream()
                .map(PlayerRepository.PendingPayment::id)
                .toList();

        repo.settlePendingPaymentsAsync(uuid, credit.newBalance(), credit.credited(), ids)
                .thenAccept(ok -> {
                    if (!ok) {
                        boolean reverted = economyService.revertPendingCredit(
                                uuid, credit.newBalance(), credit.oldBalance());
                        if (reverted) {
                            plugin.getSLF4JLogger().warn(
                                    "Не удалось сохранить зачисление pending-платежей для {} — "
                                            + "изменения в кэше откачены, платежи останутся в очереди.", uuid);
                        } else {
                            plugin.getSLF4JLogger().error(
                                    "Не удалось сохранить зачисление pending-платежей для {} и откатить кэш "
                                            + "(баланс изменился параллельно) — проверьте баланс вручную.", uuid);
                        }
                        return;
                    }
                    Schedulers.runFor(plugin, player, () -> {
                        if (!player.isOnline()) return;
                        notifier.offlinePaymentDelivered(
                                player, lastSender, credit.credited(),
                                credit.creditedPayments().size(), credit.credited());
                    });
                });
    }
}
