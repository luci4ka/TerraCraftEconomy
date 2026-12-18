package ru.terracraft.economy;

import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.milkbowl.vault.economy.Economy;
import org.bstats.bukkit.Metrics;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import ru.terracraft.economy.command.CommandRegistrar;
import ru.terracraft.economy.config.ConfigLoader;
import ru.terracraft.economy.config.PluginConfig;
import ru.terracraft.economy.db.DatabaseProvider;
import ru.terracraft.economy.db.PlayerRepository;
import ru.terracraft.economy.economy.EconomyCache;
import ru.terracraft.economy.economy.EconomyService;
import ru.terracraft.economy.economy.TerrEconomyProvider;
import ru.terracraft.economy.hook.TerrEconomyExpansion;
import ru.terracraft.economy.lang.LangManager;
import ru.terracraft.economy.listener.PlayerConnectionListener;
import ru.terracraft.economy.util.CooldownManager;
import ru.terracraft.economy.util.NotificationManager;
import ru.terracraft.economy.util.PendingPayManager;
import ru.terracraft.economy.util.UpdateNotifier;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class TerrEconomyPlugin extends JavaPlugin {

    private static final int BSTATS_ID = 35044;
    private static final long MAINTENANCE_PERIOD_SECONDS = 3600L;

    private ConfigLoader configLoader;
    private PluginConfig pluginConfig;

    private DatabaseProvider databaseProvider;
    private PlayerRepository playerRepository;
    private EconomyCache cache;
    private UpdateNotifier updateNotifier;
    private EconomyService economyService;
    private TerrEconomyProvider economyProvider;
    private LangManager langManager;
    private NotificationManager notifier;
    private PendingPayManager pendingPayManager;
    private CooldownManager cooldownManager;
    private TerrEconomyExpansion papiExpansion;

    private ScheduledTask autoSaveTask;
    private ScheduledTask pendingCleanupTask;
    private ScheduledTask maintenanceTask;

    private boolean economyRegistered = false;
    /** UUID → имя онлайн-игроков; обновляется в join/quit (Folia-безопасно, без обращения к Server из чужих потоков). */
    private final Map<UUID, String> onlinePlayers = new ConcurrentHashMap<>();

    @Override
    public void onLoad() {
        this.configLoader = new ConfigLoader(this);
        this.configLoader.load();
        this.pluginConfig = configLoader.get();

        this.langManager = new LangManager(this, pluginConfig);

        this.databaseProvider = new DatabaseProvider(this, pluginConfig);
        if (!databaseProvider.initialize()) {
            getSLF4JLogger().error("Не удалось инициализировать БД — плагин будет выключен.");
            return;
        }
        this.playerRepository = new PlayerRepository(this, databaseProvider, pluginConfig);

        this.cache = new EconomyCache(pluginConfig);
        this.economyService = new EconomyService(cache, playerRepository, pluginConfig, getLogger());
        this.economyProvider = new TerrEconomyProvider(this, economyService, pluginConfig);

        getServer().getServicesManager().register(
                Economy.class,
                economyProvider,
                this,
                ServicePriority.High);
        this.economyRegistered = true;

        getSLF4JLogger().info("Economy-сервис зарегистрирован (onLoad).");
    }

    @Override
    public void onEnable() {
        if (!economyRegistered || playerRepository == null) {
            getSLF4JLogger().error("Инициализация не завершена (БД/Vault) — выключаю плагин.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        this.notifier = new NotificationManager(pluginConfig, langManager);
        this.pendingPayManager = new PendingPayManager(pluginConfig);
        this.cooldownManager = new CooldownManager(pluginConfig);

        registerPapi();
        registerVault2();

        getServer().getPluginManager().registerEvents(
                new PlayerConnectionListener(this, cache, playerRepository,
                        pluginConfig, economyService, notifier),
                this);

        // Нативный Brigadier Paper: команды регистрируются через lifecycle-событие.
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                new CommandRegistrar(this).register(event.registrar()));

        scheduleTasks();

        new Metrics(this, BSTATS_ID);

        this.updateNotifier = new UpdateNotifier(this, pluginConfig);
        this.updateNotifier.checkAsync();

        getSLF4JLogger().info("TerrEconomy включён.");
    }

    // ============ Планировщики (Paper + Folia) ============

    private void scheduleTasks() {
        long intervalSec = Math.max(1L, pluginConfig.economy.autoSaveInterval);

        // Автосейв + обслуживание кэша в одном таске: эвикция всегда идёт ПОСЛЕ flush.
        autoSaveTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> autoSaveAndMaintain(),
                intervalSec, intervalSec, TimeUnit.SECONDS);

        pendingCleanupTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> pendingPayManager.cleanup(),
                60L, 60L, TimeUnit.SECONDS);

        maintenanceTask = getServer().getAsyncScheduler().runAtFixedRate(
                this,
                task -> runDbMaintenance(),
                300L, MAINTENANCE_PERIOD_SECONDS, TimeUnit.SECONDS);
    }

    private void cancelTasks() {
        if (autoSaveTask != null) {
            autoSaveTask.cancel();
            autoSaveTask = null;
        }
        if (pendingCleanupTask != null) {
            pendingCleanupTask.cancel();
            pendingCleanupTask = null;
        }
        if (maintenanceTask != null) {
            maintenanceTask.cancel();
            maintenanceTask = null;
        }
    }

    /**
     * Автосейв инкрементальный: только изменённые записи, с версиями.
     * При сбое flush dirty-пометка НЕ снимается — данные повторятся на следующем тике.
     */
    public void flushDirtyAsync() {
        if (playerRepository == null || economyService == null) return;
        var snapshot = economyService.snapshotDirty();
        if (snapshot.isEmpty()) return;

        playerRepository.flushAllAsync(snapshot.balances()).thenAccept(ok -> {
            if (ok) {
                economyService.clearDirty(snapshot);
            } else {
                getSLF4JLogger().warn(
                        "Автосейв не удался — {} записей останутся в dirty-set до следующего раза.",
                        snapshot.balances().size());
            }
        });
    }

    private void autoSaveAndMaintain() {
        if (playerRepository == null || economyService == null || cache == null) return;

        var snapshot = economyService.snapshotDirty();
        if (snapshot.isEmpty()) {
            maintainCache();
            return;
        }
        playerRepository.flushAllAsync(snapshot.balances()).thenAccept(ok -> {
            if (ok) {
                economyService.clearDirty(snapshot);
            } else {
                getSLF4JLogger().warn(
                        "Автосейв не удался — {} записей останутся в dirty-set до следующего раза.",
                        snapshot.balances().size());
            }
            maintainCache();
        });
    }

    private void maintainCache() {
        if (cache == null) return;
        long ttlMs = Math.max(1L, pluginConfig.economy.autoSaveInterval) * 1000L * 4;
        int removed = cache.evictIdle(ttlMs, this::isOnline);
        if (cache.isOverflowRequested()) {
            removed += cache.evictOverflow(this::isOnline);
        }
        if (removed > 0) {
            getSLF4JLogger().debug("EconomyCache: вытеснено {} неактивных записей.", removed);
        }
    }

    private void runDbMaintenance() {
        if (playerRepository == null) return;

        int maxAgeDays = Math.max(1, pluginConfig.pay.orphanedPendingMaxAgeDays);
        playerRepository.deleteOrphanedPendingPaymentsAsync(maxAgeDays).thenAccept(removed -> {
            if (removed != null && removed > 0) {
                getSLF4JLogger().info("Удалено «мёртвых» pending-платежей: {}", removed);
            }
        });

        int retentionDays = pluginConfig.database.transactionsRetentionDays;
        if (retentionDays > 0) {
            playerRepository.pruneTransactionsAsync(retentionDays).thenAccept(removed -> {
                if (removed != null && removed > 0) {
                    getSLF4JLogger().info("Очищено старых записей аудита: {}", removed);
                }
            });
        }
    }

    // ============ Онлайн-трекер ============

    public void markOnline(Player player) {
        onlinePlayers.put(player.getUniqueId(), player.getName());
        langManager.updatePlayerLocale(player);
    }

    public void markOffline(UUID uuid) {
        onlinePlayers.remove(uuid);
        langManager.removePlayerLocale(uuid);
        if (cooldownManager != null) cooldownManager.clear(uuid);
    }

    public boolean isOnline(UUID uuid) {
        return onlinePlayers.containsKey(uuid);
    }

    public Collection<String> onlineNames() {
        return List.copyOf(onlinePlayers.values());
    }

    public Map<UUID, String> onlinePlayersSnapshot() {
        return Map.copyOf(onlinePlayers);
    }

    // ============ Vault 2 (VaultUnlocked) ============

    private void registerVault2() {
        if (!pluginConfig.integrations.vault2) return;
        try {
            Class<?> hook = Class.forName("ru.terracraft.economy.hook.Vault2Hook");
            boolean ok = (boolean) hook
                    .getMethod("register", TerrEconomyPlugin.class,
                            ru.terracraft.economy.economy.EconomyService.class, PluginConfig.class)
                    .invoke(null, this, economyService, pluginConfig);
            if (ok) {
                getSLF4JLogger().info("Vault 2 (VaultUnlocked) провайдер зарегистрирован.");
            }
        } catch (Throwable t) {
            getSLF4JLogger().debug("Vault 2 API недоступен: {}", t.toString());
        }
    }

    private void unregisterVault2() {
        try {
            Class<?> hook = Class.forName("ru.terracraft.economy.hook.Vault2Hook");
            hook.getMethod("unregister", TerrEconomyPlugin.class).invoke(null, this);
        } catch (Throwable ignored) {
        }
    }

    // ============ PAPI ============

    private void registerPapi() {
        if (!getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) return;
        this.papiExpansion = new TerrEconomyExpansion(this, economyService, pluginConfig, langManager);
        this.papiExpansion.register();
    }

    private void unregisterPapi() {
        if (this.papiExpansion == null) return;
        try {
            this.papiExpansion.unregister();
        } catch (RuntimeException e) {
            getSLF4JLogger().debug("unregister PAPI: {}", e.getMessage());
        }
        this.papiExpansion = null;
    }

    @Override
    public void onDisable() {
        cancelTasks();

        unregisterPapi();
        unregisterVault2();
        langManager.clearPlayerLocales();
        onlinePlayers.clear();
        if (cooldownManager != null) {
            cooldownManager.clearAll();
        }

        // Полный flush — гарантия, что все балансы уйдут в БД.
        if (cache != null && playerRepository != null) {
            try {
                playerRepository.flushAll(cache.snapshot());
            } catch (Throwable t) {
                getSLF4JLogger().warn("Не удалось сохранить балансы при выключении: {}", t.getMessage());
            }
        }

        if (playerRepository != null) {
            playerRepository.shutdown();
        }

        if (databaseProvider != null) {
            databaseProvider.close();
        }

        if (economyRegistered) {
            getServer().getServicesManager().unregister(Economy.class, economyProvider);
            economyRegistered = false;
        }

        getSLF4JLogger().info("TerrEconomy выключен.");
    }

    public void reloadPlugin() {
        if (!economyRegistered) {
            getSLF4JLogger().warn("Перезагрузка невозможна: плагин ещё не инициализирован.");
            return;
        }

        configLoader.load();
        langManager.reload();
        cooldownManager.clearAll();

        unregisterPapi();
        registerPapi();

        // Сбросить накопленные изменения перед сменой интервала (без блокировки потока).
        flushDirtyAsync();

        cancelTasks();
        scheduleTasks();

        getSLF4JLogger().info("Конфигурация перезагружена.");
    }

    // ============ Геттеры ============

    public ConfigLoader getConfigLoader() { return configLoader; }
    public PluginConfig getPluginConfig() { return pluginConfig; }
    public LangManager getLangManager() { return langManager; }
    public EconomyService getEconomyService() { return economyService; }
    public EconomyCache getCache() { return cache; }
    public PlayerRepository getPlayerRepository() { return playerRepository; }
    public NotificationManager getNotifier() { return notifier; }
    public PendingPayManager getPendingPayManager() { return pendingPayManager; }
    public CooldownManager getCooldownManager() { return cooldownManager; }
}
