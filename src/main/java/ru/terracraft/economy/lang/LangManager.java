package ru.terracraft.economy.lang;

import de.exlll.configlib.Configuration;
import de.exlll.configlib.YamlConfigurationProperties;
import de.exlll.configlib.YamlConfigurationStore;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import ru.terracraft.economy.config.PluginConfig;

import java.io.File;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

public class LangManager {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    /** Встроенный fallback для критичных ключей — на случай, если locale-файл не загрузился. */
    private static final Map<String, String> FALLBACK = Map.of(
            "general.no-permission", "<red>You don't have permission.",
            "general.player-not-found", "<red>Player <yellow><target></yellow> not found.",
            "general.player-never-joined", "<red>Player <yellow><target></yellow> has never joined the server.",
            "general.invalid-amount", "<red>Invalid amount.",
            "general.negative-amount", "<red>Amount must be positive.",
            "general.self-action", "<red>You cannot perform this action on yourself.",
            "general.reloaded", "<green>Configuration and language files reloaded.",
            "general.rate-limit", "<red>Please wait <yellow><seconds></yellow> sec.",
            "pay.insufficient-funds", "<red>Insufficient funds.",
            "pay.target-max-balance", "<red>Target has reached max balance."
    );

    private final Plugin plugin;
    private final PluginConfig config;

    private volatile String defaultLocale;

    private final Map<String, Map<String, String>> localeCache = new ConcurrentHashMap<>();
    /** Ключи из ресурсов jar — используются, если в файле игрока ключа ещё нет (после обновления плагина). */
    private final Map<String, Map<String, String>> bundledDefaults = new ConcurrentHashMap<>();
    private final Map<String, String> prefixCache = new ConcurrentHashMap<>();
    private final Map<String, CurrencyForms> currencyCache = new ConcurrentHashMap<>();
    /** Кэш клиентской локали игроков: обновляется при входе, чтобы не трогать Player из чужих потоков. */
    private final Map<UUID, String> playerLocales = new ConcurrentHashMap<>();

    public LangManager(Plugin plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
        reload();
    }

    public void reload() {
        this.defaultLocale = config.lang.locale;
        localeCache.clear();
        bundledDefaults.clear();
        prefixCache.clear();
        currencyCache.clear();

        loadLocale(defaultLocale);
        if (!defaultLocale.equals("en_US")) {
            loadLocale("en_US");
        }

        if (!localeCache.containsKey(defaultLocale)) {
            plugin.getLogger().severe(
                    "Локаль по умолчанию '" + defaultLocale + "' не загружена — "
                            + "использую встроенный fallback для критичных ключей.");
        }
    }

    private void loadLocale(String locale) {
        String fileName = "lang/" + locale + ".yml";
        File langFile = new File(plugin.getDataFolder(), fileName);

        if (!langFile.exists()) {
            langFile.getParentFile().mkdirs();
            try {
                plugin.saveResource(fileName, false);
            } catch (IllegalArgumentException e) {
                plugin.getLogger().warning("Ресурс " + fileName + " отсутствует в jar: " + e.getMessage());
                return;
            }
        }

        YamlConfigurationProperties props = YamlConfigurationProperties.newBuilder().build();
        YamlConfigurationStore<LangFile> store = new YamlConfigurationStore<>(LangFile.class, props);

        // 1) дефолты из jar (могут содержать ключи, появившиеся в новой версии плагина)
        try (InputStream in = plugin.getResource(fileName)) {
            if (in != null) {
                LangFile defaults = store.read(in);
                if (defaults.messages != null) {
                    bundledDefaults.put(locale, Map.copyOf(defaults.messages));
                }
            }
        } catch (Exception e) {
            plugin.getLogger().fine("Не удалось прочитать встроенные языковые ресурсы " + fileName
                    + ": " + e.getMessage());
        }

        // 2) пользовательский файл
        try {
            LangFile langFileObj = store.load(langFile.toPath());
            prefixCache.put(locale, langFileObj.prefix != null
                    ? langFileObj.prefix
                    : "<dark_gray>[<gold>TerrEconomy<dark_gray>] <reset>");
            localeCache.put(locale,
                    langFileObj.messages != null ? new HashMap<>(langFileObj.messages) : Map.of());
            currencyCache.put(locale, new CurrencyForms(
                    langFileObj.currency.singular,
                    langFileObj.currency.pluralFew,
                    langFileObj.currency.pluralMany));
        } catch (Exception e) {
            plugin.getLogger().log(Level.SEVERE,
                    "Не удалось загрузить " + fileName + ": " + e.getMessage(), e);
        }
    }

    // ============ Локаль игрока ============

    /**
     * Кэширует локаль игрока. Вызывать в {@code PlayerJoinEvent} (поток региона игрока).
     */
    public void updatePlayerLocale(Player player) {
        if (player == null) return;
        try {
            playerLocales.put(player.getUniqueId(), localeCodeFor(player.locale()));
        } catch (RuntimeException e) {
            plugin.getLogger().fine("Не удалось прочитать локаль игрока: " + e.getMessage());
        }
    }

    public void removePlayerLocale(UUID uuid) {
        if (uuid != null) playerLocales.remove(uuid);
    }

    public void clearPlayerLocales() {
        playerLocales.clear();
    }

    private String localeCodeFor(Locale locale) {
        if (locale == null) return defaultLocale;
        String code = locale.getLanguage() + "_" + locale.getCountry();
        if (localeCache.containsKey(code)) return code;
        String byLang = findLocaleByLanguage(locale.getLanguage());
        return byLang != null ? byLang : defaultLocale;
    }

    private String resolveLocale(Player player) {
        if (player == null) return defaultLocale;
        String cached = playerLocales.get(player.getUniqueId());
        if (cached != null) return cached;
        try {
            String code = localeCodeFor(player.locale());
            playerLocales.put(player.getUniqueId(), code);
            return code;
        } catch (RuntimeException e) {
            // На Folia чтение сущности из чужого потока может быть запрещено —
            // безопасно откатываемся на локаль по умолчанию.
            return defaultLocale;
        }
    }

    private String findLocaleByLanguage(String lang) {
        for (String key : localeCache.keySet()) {
            if (key.startsWith(lang + "_")) return key;
        }
        return null;
    }

    public String raw(Player player, LangKey key) {
        return rawFor(resolveLocale(player), key);
    }

    private String rawFor(String locale, LangKey key) {
        String k = key.key();
        Map<String, String> map = localeCache.get(locale);
        if (map != null) {
            String value = map.get(k);
            if (value != null) return value;
        }
        Map<String, String> defaults = bundledDefaults.get(locale);
        if (defaults != null) {
            String value = defaults.get(k);
            if (value != null) return value;
        }
        String fallback = FALLBACK.get(k);
        if (fallback != null) return fallback;
        return "<red>Missing lang key: " + k;
    }

    public Component msgNoPrefix(Player player, LangKey key, Map<String, String> placeholders) {
        return deserialize(rawFor(resolveLocale(player), key), placeholders);
    }

    public Component msgNoPrefix(Player player, LangKey key) {
        return msgNoPrefix(player, key, null);
    }

    public Component msg(Player player, LangKey key, Map<String, String> placeholders) {
        String locale = resolveLocale(player);
        String prefix = prefixCache.getOrDefault(locale, "");
        return deserialize(prefix + rawFor(locale, key), placeholders);
    }

    public Component msg(Player player, LangKey key) {
        return msg(player, key, null);
    }

    public Component msg(LangKey key, Map<String, String> placeholders) {
        String prefix = prefixCache.getOrDefault(defaultLocale, "");
        return deserialize(prefix + rawFor(defaultLocale, key), placeholders);
    }

    public Component msg(LangKey key) {
        return msg(key, null);
    }

    public Component msgNoPrefix(LangKey key, Map<String, String> placeholders) {
        return deserialize(rawFor(defaultLocale, key), placeholders);
    }

    public String getPrefix() {
        return prefixCache.getOrDefault(defaultLocale, "");
    }

    public String abbrevSuffix(LangKey key) {
        Map<String, String> map = localeCache.getOrDefault(defaultLocale, Map.of());
        return map.getOrDefault(key.key(), key.key());
    }

    public String abbrevSuffix(Player player, LangKey key) {
        String locale = resolveLocale(player);
        Map<String, String> map = localeCache.getOrDefault(locale, Map.of());
        return map.getOrDefault(key.key(), key.key());
    }

    // ============ Плюрализация валюты ============

    /**
     * Возвращает название валюты в правильной форме для числа.
     * <ul>
     *   <li>{@code ru_*} — 3 формы (singular/few/many) по русским правилам;</li>
     *   <li>остальные — 2 формы (singular для 1, pluralMany для всего остального).</li>
     * </ul>
     */
    public String currencyFor(Player player, BigDecimal amount) {
        return currencyFor(resolveLocale(player), amount);
    }

    public String currencyFor(String locale, BigDecimal amount) {
        CurrencyForms forms = currencyCache.get(locale);
        if (forms == null) forms = currencyCache.get(defaultLocale);
        if (forms == null) return "";

        long n = amount.abs().setScale(0, RoundingMode.HALF_UP).longValue();
        long mod100 = n % 100;
        long mod10 = n % 10;

        if (locale.startsWith("ru")) {
            if (mod100 >= 11 && mod100 <= 14) return forms.pluralMany;
            if (mod10 == 1) return forms.singular;
            if (mod10 >= 2 && mod10 <= 4) return forms.pluralFew;
            return forms.pluralMany;
        }
        // en / default: 2 формы
        return n == 1 ? forms.singular : forms.pluralMany;
    }

    /**
     * Форматирует сумму с плюрализованным названием валюты (без символа валюты).
     */
    public Component formatCurrency(Player player, BigDecimal amount) {
        String currency = currencyFor(player, amount);
        return Component.text(amount.toPlainString() + " " + currency);
    }

    /**
     * То же, но с локализованным цветом/форматом из YAML: ключ {@code currency.format}.
     */
    public Component formatCurrencyStyled(Player player, BigDecimal amount) {
        String template = rawFor(resolveLocale(player), LangKey.CURRENCY_FORMAT);
        if (template.startsWith("<red>Missing lang key")) {
            return formatCurrency(player, amount);
        }
        return deserialize(template, Map.of(
                "amount", amount.toPlainString(),
                "currency", currencyFor(player, amount)
        ));
    }

    // ============ Внутреннее ============

    private Component deserialize(String template, Map<String, String> placeholders) {
        try {
            if (placeholders == null || placeholders.isEmpty()) {
                return MM.deserialize(template);
            }
            TagResolver.Builder builder = TagResolver.builder();
            for (var e : placeholders.entrySet()) {
                builder.resolver(Placeholder.unparsed(e.getKey(), e.getValue()));
            }
            return MM.deserialize(template, builder.build());
        } catch (Exception e) {
            plugin.getLogger().warning("Ошибка MiniMessage: " + e.getMessage()
                    + " в строке: " + template);
            try {
                return Component.text(MM.stripTags(template));
            } catch (Exception ignored) {
                return Component.text(template);
            }
        }
    }

    private record CurrencyForms(String singular, String pluralFew, String pluralMany) {}

    @Configuration
    public static final class LangFile {
        public String prefix = "<dark_gray>[<gold>TerrEconomy<dark_gray>] <reset>";
        public Map<String, String> messages = new HashMap<>();
        public CurrencyConfig currency = new CurrencyConfig();

        @Configuration
        public static final class CurrencyConfig {
            public String singular = "coin";
            public String pluralFew = "coins";
            public String pluralMany = "coins";
        }
    }
}
