package ru.terracraft.economy.economy;

import net.milkbowl.vault2.economy.AccountPermission;
import net.milkbowl.vault2.economy.Economy;
import net.milkbowl.vault2.economy.EconomyResponse;
import org.bukkit.plugin.Plugin;
import ru.terracraft.economy.config.PluginConfig;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Провайдер Vault 2 (VaultUnlocked): BigDecimal-балансы, UUID-аккаунты.
 * <p>Плагин поддерживает одну валюту ({@code economy.currency-name-plural}) и не
 * поддерживает shared-аккаунты; параметры {@code serverName}/{@code worldName}
 * игнорируются (одно-серверная экономика).
 * <p>Класс загружается только если на сервере присутствует VaultUnlocked API
 * (проверка — в {@code TerrEconomyPlugin}); иначе класс не загружается вообще.
 */
@SuppressWarnings({"unused", "deprecation"})
public class TerrEconomyVault2Provider implements Economy {

    private final Plugin plugin;
    private final EconomyService service;
    private final PluginConfig config;

    public TerrEconomyVault2Provider(Plugin plugin, EconomyService service, PluginConfig config) {
        this.plugin = plugin;
        this.service = service;
        this.config = config;
    }

    @Override public boolean isEnabled() { return plugin.isEnabled(); }
    @Override public String getName() { return "TerrEconomy"; }
    @Override public boolean hasSharedAccountSupport() { return false; }
    @Override public boolean hasMultiCurrencySupport() { return false; }

    @Override
    public int fractionalDigits(String currency) {
        return config.economy.fractionalDigits;
    }

    @Override
    public String format(BigDecimal amount) {
        return config.economy.currencySymbol + scale(amount).toPlainString();
    }

    @Override
    public String format(String currency, BigDecimal amount) {
        return format(amount);
    }

    @Override
    public String format(BigDecimal amount, String currency) {
        return format(amount);
    }

    @Override
    public String format(String serverName, BigDecimal amount, String currency) {
        return format(amount);
    }

    @Override
    public boolean hasCurrency(String currency) {
        return currency == null || currency.isBlank() || currency.equalsIgnoreCase(defaultCurrency());
    }

    @Override
    public String getDefaultCurrency(String serverName) {
        return defaultCurrency();
    }

    private String defaultCurrency() {
        String plural = config.economy.currencyNamePlural;
        return plural != null && !plural.isBlank() ? plural : "coin";
    }

    @Override
    public String defaultCurrencyNamePlural(String currency) {
        return config.economy.currencyNamePlural;
    }

    @Override
    public String defaultCurrencyNameSingular(String currency) {
        return config.economy.currencyNameSingular;
    }

    @Override
    public Collection<String> currencies() {
        return List.of(defaultCurrency());
    }

    private boolean currencySupported(String currency) {
        return currency == null || currency.isBlank() || currency.equalsIgnoreCase(defaultCurrency());
    }

    // ============ Аккаунты ============

    @Override
    public boolean createAccount(UUID uuid, String name) {
        if (uuid == null) return false;
        if (service.hasAccountLoadingIfNeeded(uuid)) return false;
        service.createAccount(uuid, name);
        return true;
    }

    @Override
    public boolean createAccount(UUID uuid, String name, boolean initialBalance) {
        return createAccount(uuid, name);
    }

    @Override
    public boolean createAccount(UUID uuid, String name, String worldName) {
        return createAccount(uuid, name);
    }

    @Override
    public boolean createAccount(UUID uuid, String name, String worldName, boolean initialBalance) {
        return createAccount(uuid, name);
    }

    @Override
    public Map<UUID, String> getUUIDNameMap() {
        return plugin instanceof ru.terracraft.economy.TerrEconomyPlugin p
                ? p.onlinePlayersSnapshot()
                : Map.of();
    }

    @Override
    public Optional<String> getAccountName(UUID uuid) {
        if (uuid == null) return Optional.empty();
        String name = plugin instanceof ru.terracraft.economy.TerrEconomyPlugin p
                ? p.getPlayerRepository().getNameByUuid(uuid)
                : "Unknown";
        return "Unknown".equals(name) ? Optional.empty() : Optional.of(name);
    }

    @Override
    public boolean hasAccount(UUID uuid) {
        return service.hasAccountLoadingIfNeeded(uuid);
    }

    @Override
    public boolean hasAccount(UUID uuid, String serverName) {
        return hasAccount(uuid);
    }

    @Override
    public boolean renameAccount(UUID uuid, String newName) {
        if (uuid == null || newName == null || newName.isBlank()) return false;
        if (plugin instanceof ru.terracraft.economy.TerrEconomyPlugin p) {
            p.getPlayerRepository().updateNameAsync(uuid, newName);
            return true;
        }
        return false;
    }

    @Override
    public boolean renameAccount(String serverName, UUID uuid, String newName) {
        return renameAccount(uuid, newName);
    }

    @Override
    public boolean deleteAccount(String serverName, UUID uuid) {
        return uuid != null && service.deleteAccount(uuid);
    }

    @Override
    public boolean accountSupportsCurrency(String serverName, UUID uuid, String currency) {
        return currencySupported(currency);
    }

    @Override
    public boolean accountSupportsCurrency(String serverName, UUID uuid, String worldName, String currency) {
        return currencySupported(currency);
    }

    // ============ Баланс ============

    @Override
    public BigDecimal getBalance(String serverName, UUID uuid) {
        return service.getBalanceLoadingIfNeeded(uuid);
    }

    @Override
    public BigDecimal getBalance(String serverName, UUID uuid, String worldName) {
        return getBalance(serverName, uuid);
    }

    @Override
    public BigDecimal getBalance(String serverName, UUID uuid, String worldName, String currency) {
        if (!currencySupported(currency)) return BigDecimal.ZERO;
        return getBalance(serverName, uuid);
    }

    @Override
    public boolean has(String serverName, UUID uuid, BigDecimal amount) {
        return service.hasEnough(uuid, amount);
    }

    @Override
    public boolean has(String serverName, UUID uuid, String worldName, BigDecimal amount) {
        return has(serverName, uuid, amount);
    }

    @Override
    public boolean has(String serverName, UUID uuid, String worldName, String currency, BigDecimal amount) {
        return currencySupported(currency) && has(serverName, uuid, amount);
    }

    @Override
    public EconomyResponse set(String serverName, UUID uuid, BigDecimal amount) {
        if (uuid == null) return failure("Player not found", BigDecimal.ZERO);
        if (amount == null || amount.signum() < 0) return failure("Amount cannot be negative", getBalance(serverName, uuid));
        BigDecimal newBalance = service.set(uuid, amount);
        return success(scale(amount), newBalance);
    }

    @Override
    public EconomyResponse set(String serverName, UUID uuid, String worldName, BigDecimal amount) {
        return set(serverName, uuid, amount);
    }

    @Override
    public EconomyResponse set(String serverName, UUID uuid, String worldName, String currency, BigDecimal amount) {
        return currencySupported(currency) ? set(serverName, uuid, amount) : failure("Unsupported currency", getBalance(serverName, uuid));
    }

    @Override
    public EconomyResponse withdraw(String serverName, UUID uuid, BigDecimal amount) {
        if (uuid == null) return failure("Player not found", BigDecimal.ZERO);
        if (amount == null || amount.signum() < 0) return failure("Amount cannot be negative", getBalance(serverName, uuid));
        BigDecimal scaled = scale(amount);
        if (scaled.signum() == 0) return success(BigDecimal.ZERO, getBalance(serverName, uuid));
        BigDecimal newBalance = service.withdraw(uuid, scaled);
        if (newBalance == null) {
            return new EconomyResponse(BigDecimal.ZERO, getBalance(serverName, uuid),
                    EconomyResponse.ResponseType.FAILURE, "Insufficient funds");
        }
        return success(scaled, newBalance);
    }

    @Override
    public EconomyResponse withdraw(String serverName, UUID uuid, String worldName, BigDecimal amount) {
        return withdraw(serverName, uuid, amount);
    }

    @Override
    public EconomyResponse withdraw(String serverName, UUID uuid, String worldName, String currency, BigDecimal amount) {
        return currencySupported(currency) ? withdraw(serverName, uuid, amount)
                : failure("Unsupported currency", getBalance(serverName, uuid));
    }

    @Override
    public EconomyResponse deposit(String serverName, UUID uuid, BigDecimal amount) {
        if (uuid == null) return failure("Player not found", BigDecimal.ZERO);
        if (amount == null || amount.signum() < 0) return failure("Amount cannot be negative", getBalance(serverName, uuid));
        BigDecimal scaled = scale(amount);
        if (scaled.signum() == 0) return success(BigDecimal.ZERO, getBalance(serverName, uuid));
        if (!service.depositAllOrNothing(uuid, scaled)) {
            return new EconomyResponse(BigDecimal.ZERO, getBalance(serverName, uuid),
                    EconomyResponse.ResponseType.FAILURE, "Max balance exceeded");
        }
        return success(scaled, getBalance(serverName, uuid));
    }

    @Override
    public EconomyResponse deposit(String serverName, UUID uuid, String worldName, BigDecimal amount) {
        return deposit(serverName, uuid, amount);
    }

    @Override
    public EconomyResponse deposit(String serverName, UUID uuid, String worldName, String currency, BigDecimal amount) {
        return currencySupported(currency) ? deposit(serverName, uuid, amount)
                : failure("Unsupported currency", getBalance(serverName, uuid));
    }

    // ============ Shared-аккаунты (не поддерживаются) ============

    @Override public boolean createSharedAccount(String serverName, UUID uuid, String name, UUID creator) { return false; }
    @Override public boolean isAccountOwner(String serverName, UUID uuid, UUID owner) { return false; }
    @Override public boolean setOwner(String serverName, UUID uuid, UUID owner) { return false; }
    @Override public boolean isAccountMember(String serverName, UUID uuid, UUID member) { return false; }
    @Override public boolean addAccountMember(String serverName, UUID uuid, UUID member) { return false; }
    @Override public boolean addAccountMember(String serverName, UUID uuid, UUID member, AccountPermission... permissions) { return false; }
    @Override public boolean removeAccountMember(String serverName, UUID uuid, UUID member) { return false; }
    @Override public boolean hasAccountPermission(String serverName, UUID uuid, UUID member, AccountPermission permission) { return false; }
    @Override public boolean updateAccountPermission(String serverName, UUID uuid, UUID member, AccountPermission permission, boolean value) { return false; }

    // ============ Внутреннее ============

    private BigDecimal scale(BigDecimal amount) {
        return amount.setScale(config.economy.fractionalDigits, RoundingMode.HALF_UP);
    }

    private EconomyResponse success(BigDecimal amount, BigDecimal balance) {
        return new EconomyResponse(amount, balance, EconomyResponse.ResponseType.SUCCESS, null);
    }

    private EconomyResponse failure(String message, BigDecimal balance) {
        return new EconomyResponse(BigDecimal.ZERO, balance, EconomyResponse.ResponseType.FAILURE, message);
    }
}
