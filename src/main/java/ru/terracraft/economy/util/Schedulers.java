package ru.terracraft.economy.util;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Единые точки планирования, работающие и на Paper, и на Folia.
 * <p>Всё, что обращается к сущности (игроку), выполняется через его
 * {@code EntityScheduler}; глобальные действия — через {@code GlobalRegionScheduler}.
 */
public final class Schedulers {

    private Schedulers() {}

    /** Выполнить действие в потоке, безопасном для указанного игрока (или глобально, если уже нельзя). */
    public static void runFor(Plugin plugin, Player player, Runnable action) {
        if (player == null) {
            runGlobal(plugin, action);
            return;
        }
        var task = player.getScheduler().run(plugin, scheduled -> action.run(), () -> {});
        if (task == null) {
            // Игрок уже выбыл (вышел/умер/телепорт) — действие никому не нужно.
            // (для денежных операций вызывающий код выполняет персист до планирования)
        }
    }

    /** Выполнить действие в потоке, безопасном для отправителя команды. */
    public static void runFor(Plugin plugin, CommandSender sender, Runnable action) {
        if (sender instanceof Player player) {
            runFor(plugin, player, action);
        } else {
            runGlobal(plugin, action);
        }
    }

    public static void runGlobal(Plugin plugin, Runnable action) {
        plugin.getServer().getGlobalRegionScheduler().run(plugin, scheduled -> action.run());
    }
}
