package ru.terracraft.economy.command;

import io.papermc.paper.command.brigadier.Commands;
import ru.terracraft.economy.TerrEconomyPlugin;

/**
 * Регистрация команд через нативный Brigadier Paper
 * (lifecycle-событие {@code LifecycleEvents.COMMANDS}).
 * <p>При {@code /eco reload} команды не перерегистрируются: узлы читают
 * актуальные конфиг/сервисы через {@link TerrEconomyPlugin}.
 */
public class CommandRegistrar {

    private final TerrEconomyPlugin plugin;

    public CommandRegistrar(TerrEconomyPlugin plugin) {
        this.plugin = plugin;
    }

    public void register(Commands commands) {
        new BalanceCommandNode(plugin).register(commands);
        new PayCommandNode(plugin).register(commands);
        new BaltopCommandNode(plugin).register(commands);
        new TerrEcoAdminCommandNode(plugin).register(commands);
    }
}
