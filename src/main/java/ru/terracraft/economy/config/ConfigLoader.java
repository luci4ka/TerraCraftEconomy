package ru.terracraft.economy.config;

import de.exlll.configlib.YamlConfigurationProperties;
import de.exlll.configlib.YamlConfigurationStore;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.nio.file.Path;
import java.util.logging.Level;

public class ConfigLoader {

    private final Plugin plugin;
    private final YamlConfigurationStore<PluginConfig> store;
    private final Path configPath;
    private PluginConfig config;

    public ConfigLoader(Plugin plugin) {
        this.plugin = plugin;
        this.configPath = new File(plugin.getDataFolder(), "config.yml").toPath();

        YamlConfigurationProperties props = YamlConfigurationProperties.newBuilder()
                .header("""
                        TerrEconomy — конфигурация
                        Документация: terracraft.net.ru
                        
                        Подключение к БД настраивается в plugins/MineSQL/config.yml.
                        В этом файле укажите только ID источника данных (database.sourceId).
                        """)
                .build();

        this.store = new YamlConfigurationStore<>(PluginConfig.class, props);
    }

    /**
     * Загружает конфиг. После первого вызова {@link #get()} всегда возвращает
     * один и тот же инстанс: при последующих вызовах поля копируются «на месте»,
     * чтобы держатели ссылки (EconomyCache, EconomyService и т.п.) увидели
     * обновлённые значения без пересоздания.
     *
     * <p><b>Важно:</b> при добавлении нового поля в {@link PluginConfig}
     * обязательно обнови {@link #copyInto(PluginConfig, PluginConfig)},
     * иначе reload не подхватит его у держателей ссылки.
     */
    public void load() {
        try {
            PluginConfig fresh = store.update(configPath);
            if (fresh == null) {
                plugin.getLogger().warning(
                        "store.update() вернул null — оставляю текущий конфиг.");
                if (config == null) {
                    config = new PluginConfig();
                }
                return;
            }
            if (config == null) {
                config = fresh;
            } else {
                copyInto(fresh, config);
            }
            validate(config);
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE,
                    "Не удалось загрузить config.yml: " + e.getMessage(), e);
            if (config == null) {
                config = new PluginConfig();
                validate(config);
            }
        }
    }

    /**
     * Приводит значения конфига к безопасным диапазонам, чтобы ошибка в YAML
     * не превращалась в потерю данных или поломку экономики.
     */
    private void validate(PluginConfig cfg) {
        var eco = cfg.economy;
        if (eco.fractionalDigits < 0 || eco.fractionalDigits > DatabaseScale.MAX) {
            int clamped = Math.clamp(eco.fractionalDigits, 0, DatabaseScale.MAX);
            plugin.getLogger().warning(
                    "economy.fractional-digits=%d вне диапазона 0..%d — использую %d"
                            .formatted(eco.fractionalDigits, DatabaseScale.MAX, clamped));
            eco.fractionalDigits = clamped;
        }
        if (eco.maxBalance == null || eco.maxBalance.signum() <= 0) {
            plugin.getLogger().warning("economy.max-balance должен быть > 0 — использую 1 000 000 000");
            eco.maxBalance = java.math.BigDecimal.valueOf(1_000_000_000L);
        }
        if (eco.startingBalance == null) {
            eco.startingBalance = java.math.BigDecimal.ZERO;
        }
        if (eco.startingBalance.signum() < 0) {
            plugin.getLogger().warning("economy.starting-balance < 0 — использую 0");
            eco.startingBalance = java.math.BigDecimal.ZERO;
        }
        if (eco.startingBalance.compareTo(eco.maxBalance) > 0) {
            plugin.getLogger().warning("economy.starting-balance > max-balance — ограничиваю max-balance");
            eco.startingBalance = eco.maxBalance;
        }
        if (eco.autoSaveInterval < 1) {
            plugin.getLogger().warning("economy.auto-save-interval < 1 — использую 1");
            eco.autoSaveInterval = 1;
        }
        if (eco.cacheMaxEntries < 1_000) {
            plugin.getLogger().warning("economy.cache-max-entries < 1000 — использую 1000");
            eco.cacheMaxEntries = 1_000;
        }

        var pay = cfg.pay;
        if (pay.taxPercent < 0 || pay.taxPercent > 100 || Double.isNaN(pay.taxPercent)) {
            double clamped = Double.isNaN(pay.taxPercent) ? 0.0 : Math.clamp(pay.taxPercent, 0.0, 100.0);
            plugin.getLogger().warning("pay.tax-percent=%.3f вне диапазона 0..100 — использую %.3f"
                    .formatted(pay.taxPercent, clamped));
            pay.taxPercent = clamped;
        }
        if (pay.minTaxAmount == null || pay.minTaxAmount.signum() < 0) {
            pay.minTaxAmount = java.math.BigDecimal.ZERO;
        }
        if (pay.maxTaxAmount == null || pay.maxTaxAmount.signum() < 0) {
            pay.maxTaxAmount = java.math.BigDecimal.ZERO;
        }
        if (pay.confirmThreshold == null || pay.confirmThreshold.signum() < 0) {
            pay.confirmThreshold = java.math.BigDecimal.ZERO;
        }
        if (pay.confirmTimeout < 1) {
            plugin.getLogger().warning("pay.confirm-timeout < 1 — использую 1");
            pay.confirmTimeout = 1;
        }
        if (pay.orphanedPendingMaxAgeDays < 1) {
            pay.orphanedPendingMaxAgeDays = 1;
        }

        var db = cfg.database;
        if (db.retryMaxAttempts < 1) db.retryMaxAttempts = 1;
        if (db.retryBaseDelayMs < 10) db.retryBaseDelayMs = 10;
        if (db.transactionsRetentionDays < 0) db.transactionsRetentionDays = 0;
        if (db.readThreads < 1) db.readThreads = 1;
        if (db.writeQueueCapacity < 256) db.writeQueueCapacity = 256;

        if (eco.currencySymbol == null) eco.currencySymbol = "$";
        if (eco.currencyNameSingular == null) eco.currencyNameSingular = "coin";
        if (eco.currencyNamePlural == null) eco.currencyNamePlural = "coins";
        if (cfg.lang.locale == null || cfg.lang.locale.isBlank()) cfg.lang.locale = "ru_RU";
    }

    private static final class DatabaseScale {
        /** Должно совпадать с DECIMAL(20, DB_SCALE) в схеме БД. */
        static final int MAX = 8;
    }

    public void save() {
        if (config != null) {
            try {
                store.save(config, configPath);
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE,
                        "Не удалось сохранить config.yml: " + e.getMessage(), e);
            }
        }
    }

    public PluginConfig get() {
        return config;
    }

    /**
     * Копирует все поля из src в dst.
     * <p><b>При добавлении поля в {@link PluginConfig} — добавь строку сюда.</b>
     */
    private void copyInto(PluginConfig src, PluginConfig dst) {
        if (src == null || dst == null) return;
        dst.lang = src.lang;
        dst.database = src.database;
        dst.economy = src.economy;
        dst.pay = src.pay;
        dst.notify = src.notify;
        dst.updates = src.updates;
        dst.rateLimit = src.rateLimit;
        dst.integrations = src.integrations;
    }
}