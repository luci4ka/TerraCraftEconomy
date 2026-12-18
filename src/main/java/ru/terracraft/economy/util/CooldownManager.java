package ru.terracraft.economy.util;

import ru.terracraft.economy.config.PluginConfig;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Простой кулдаун-менеджер: {@code Map<UUID, Map<String, Long>>} (expireAt).
 * <p>Захват кулдауна атомарен ({@code compute}); протухшие записи удаляются
 * при выходе игрока ({@link #clear(UUID)}) и при {@link #clearAll()}.
 */
public class CooldownManager {

    private final PluginConfig config;
    private final Map<UUID, Map<String, Long>> cooldowns = new ConcurrentHashMap<>();

    public CooldownManager(PluginConfig config) {
        this.config = config;
    }

    /**
     * Пытается «захватить» действие. Возвращает {@code true}, если кулдаун
     * прошёл (или отключён), иначе {@code false}.
     */
    public boolean tryAcquire(UUID uuid, String action, long cooldownMs) {
        if (cooldownMs <= 0) return true;

        long now = System.currentTimeMillis();
        boolean[] acquired = {false};
        cooldowns.compute(uuid, (key, playerMap) -> {
            Map<String, Long> map = playerMap != null ? playerMap : new ConcurrentHashMap<>();
            Long expireAt = map.get(action);
            if (expireAt == null || expireAt <= now) {
                map.put(action, now + cooldownMs);
                acquired[0] = true;
            }
            return map;
        });
        return acquired[0];
    }

    /** Оставшееся время кулдауна в мс (0 — свободно). */
    public long remaining(UUID uuid, String action) {
        Map<String, Long> playerMap = cooldowns.get(uuid);
        if (playerMap == null) return 0L;
        Long expireAt = playerMap.get(action);
        if (expireAt == null) return 0L;
        return Math.max(0L, expireAt - System.currentTimeMillis());
    }

    /** Сброс кулдаунов игрока (при выходе). */
    public void clear(UUID uuid) {
        cooldowns.remove(uuid);
    }

    /** Полный сброс (при reload). */
    public void clearAll() {
        cooldowns.clear();
    }
}
