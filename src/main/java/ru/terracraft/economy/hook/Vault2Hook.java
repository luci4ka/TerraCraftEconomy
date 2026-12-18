package ru.terracraft.economy.hook;

import org.bukkit.plugin.ServicePriority;
import ru.terracraft.economy.TerrEconomyPlugin;
import ru.terracraft.economy.config.PluginConfig;
import ru.terracraft.economy.economy.EconomyService;
import ru.terracraft.economy.economy.TerrEconomyVault2Provider;

/**
 * Изолированная точка регистрации Vault 2 (VaultUnlocked) провайдера.
 * Загружается через рефлексию из {@code TerrEconomyPlugin}: если VaultUnlocked API
 * отсутствует на сервере, класс не загружается и NoClassDefFoundError не ломает плагин.
 */
public final class Vault2Hook {

    private Vault2Hook() {}

    public static boolean register(TerrEconomyPlugin plugin, EconomyService service, PluginConfig config) {
        var provider = new TerrEconomyVault2Provider(plugin, service, config);
        var services = plugin.getServer().getServicesManager();
        if (services.getRegistration(net.milkbowl.vault2.economy.Economy.class) != null) {
            return false;
        }
        services.register(net.milkbowl.vault2.economy.Economy.class, provider, plugin, ServicePriority.Normal);
        return true;
    }

    public static void unregister(TerrEconomyPlugin plugin) {
        var services = plugin.getServer().getServicesManager();
        var registration = services.getRegistration(net.milkbowl.vault2.economy.Economy.class);
        if (registration != null && registration.getProvider() instanceof TerrEconomyVault2Provider) {
            services.unregister(net.milkbowl.vault2.economy.Economy.class, registration.getProvider());
        }
    }
}
