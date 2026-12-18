package ru.terracraft.economy.util;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Безопасный парсер денежных сумм.
 * <p>Не принимает экспоненциальную запись и строки длиннее 24 символов: это
 * исключает DoS через {@code new BigDecimal("1e999999999")} (материализация
 * гигантского числа → OOM/фриз главного потока). Поддерживает запятую как
 * десятичный разделитель.
 */
public final class Amounts {

    private static final Pattern PATTERN = Pattern.compile("^(\\d{1,15})(?:[.,](\\d{1,8}))?$");
    private static final int MAX_RAW_LENGTH = 24;

    private Amounts() {}

    public static Optional<BigDecimal> parse(String raw, int fractionalDigits) {
        if (raw == null) return Optional.empty();
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_RAW_LENGTH) return Optional.empty();

        Matcher m = PATTERN.matcher(s);
        if (!m.matches()) return Optional.empty();

        String normalized = m.group(2) == null ? m.group(1) : m.group(1) + "." + m.group(2);
        try {
            return Optional.of(new BigDecimal(normalized)
                    .setScale(fractionalDigits, RoundingMode.HALF_UP));
        } catch (NumberFormatException | ArithmeticException e) {
            return Optional.empty();
        }
    }

    /** Подсказки для аргумента суммы. */
    public static List<String> suggestions() {
        return List.of("10", "100", "1000", "10000");
    }
}
