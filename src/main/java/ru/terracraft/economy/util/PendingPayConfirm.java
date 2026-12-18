package ru.terracraft.economy.util;

import java.math.BigDecimal;
import java.util.UUID;

public record PendingPayConfirm(UUID sender, String targetName, BigDecimal amount, long expireAt) {

    public PendingPayConfirm(UUID sender, String targetName, BigDecimal amount, int timeoutSeconds) {
        this(sender, targetName, amount, System.currentTimeMillis() + timeoutSeconds * 1000L);
    }

    public boolean isExpired() {
        return System.currentTimeMillis() > expireAt;
    }
}
