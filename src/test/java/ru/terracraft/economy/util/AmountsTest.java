package ru.terracraft.economy.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmountsTest {

    @Test
    void parsesPlainInteger() {
        assertEquals(Optional.of(new BigDecimal("100.00")), Amounts.parse("100", 2));
    }

    @Test
    void acceptsCommaAndDot() {
        assertEquals(Optional.of(new BigDecimal("1.50")), Amounts.parse("1,50", 2));
        assertEquals(Optional.of(new BigDecimal("1.50")), Amounts.parse("1.50", 2));
    }

    @Test
    void roundsHalfUpToFractionalDigits() {
        assertEquals(Optional.of(new BigDecimal("1.01")), Amounts.parse("1.005", 2));
        assertEquals(Optional.of(new BigDecimal("0.00")), Amounts.parse("0.001", 2));
    }

    @Test
    void rejectsExponentNotation() {
        assertTrue(Amounts.parse("1e999999999", 2).isEmpty());
        assertTrue(Amounts.parse("1E5", 2).isEmpty());
    }

    @Test
    void rejectsNegativeAndGarbage() {
        assertTrue(Amounts.parse("-5", 2).isEmpty());
        assertTrue(Amounts.parse("abc", 2).isEmpty());
        assertTrue(Amounts.parse("", 2).isEmpty());
        assertTrue(Amounts.parse("   ", 2).isEmpty());
        assertTrue(Amounts.parse(null, 2).isEmpty());
    }

    @Test
    void rejectsHugeInputs() {
        assertTrue(Amounts.parse("12345678901234567", 2).isEmpty());
        assertTrue(Amounts.parse("9".repeat(100), 2).isEmpty());
        assertTrue(Amounts.parse("1." + "9".repeat(20), 2).isEmpty());
    }

    @Test
    void supportsZeroFractionalDigits() {
        assertEquals(Optional.of(new BigDecimal("5")), Amounts.parse("5.4", 0));
        assertEquals(Optional.of(new BigDecimal("6")), Amounts.parse("5.5", 0));
    }
}
