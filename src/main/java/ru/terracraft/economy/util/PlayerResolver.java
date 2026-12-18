package ru.terracraft.economy.util;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

/**
 * Единый резолвер игрока по нику: онлайн → usercache (Paper, in-memory).
 * <b>Не делает сетевых запросов</b> и не перебирает {@code Bukkit.getOfflinePlayers()}.
 *
 * <p>Порядок:
 * <ol>
 *   <li>{@link Bukkit#getPlayerExact(String)} — онлайн, точное совпадение, O(1).</li>
 *   <li>{@link Bukkit#getOfflinePlayerIfCached(String)} — Paper-кэш в памяти
 *       (онлайн + когда-либо заходившие). Возвращает {@code null}, если игрок
 *       никогда не заходил — это корректный сигнал для
 *       {@code GENERAL_PLAYER_NEVER_JOINED}.</li>
 * </ol>
 *
 * <p><b>Не используем</b> {@code Bukkit.getOfflinePlayer(String)}: он делает
 * блокирующий HTTP-запрос к Mojang на главном потоке.
 */
public final class PlayerResolver {

    private PlayerResolver() {}

    /**
     * @return {@link Player} если онлайн, {@link OfflinePlayer} если в usercache,
     *         {@code null} если игрок никогда не заходил.
     */
    public static OfflinePlayer resolve(String rawName) {
        if (rawName == null) return null;
        String name = rawName.trim();
        if (name.isEmpty()) return null;

        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;

        return Bukkit.getOfflinePlayerIfCached(name);
    }

    /** То же, но возвращает только онлайн-игрока. */
    public static Player resolveOnline(String rawName) {
        if (rawName == null) return null;
        String name = rawName.trim();
        if (name.isEmpty()) return null;

        Player exact = Bukkit.getPlayerExact(name);
        if (exact != null) return exact;

        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        return (cached instanceof Player p) ? p : null;
    }
}
