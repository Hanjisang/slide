package com.medreport.governance;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ValidationServiceTest {
    private final ValidationService validation = new ValidationService(null, null);

    @Test
    void comparesNumericAndJdbcDateTimeFieldsByType() {
        assertTrue(validation.crossField(Map.of("low", 2, "high", 10), "low", "<,high"));
        assertFalse(validation.crossField(Map.of("low", 10, "high", 2), "low", "<,high"));
        var early = java.sql.Timestamp.valueOf("2026-01-01 10:00:00");
        var late = LocalDateTime.of(2026, 1, 1, 11, 0);
        assertTrue(validation.crossField(Map.of("start", early, "end", late), "start", "<,end"));
    }

    @Test
    void validatesConfiguredRangeAndRejectsInvalidValuesAndRules() {
        assertTrue(validation.passes("RANGE", 0, "0,150"));
        assertTrue(validation.passes("RANGE", 150, "0,150"));
        assertFalse(validation.passes("RANGE", 151, "0,150"));
        assertThrows(IllegalArgumentException.class, () -> validation.passes("RANGE", "NaN", "0,150"));
        assertThrows(IllegalArgumentException.class, () -> validation.passes("RANGE", null, "bad"));
        assertThrows(IllegalArgumentException.class, () -> validation.passes("UNKNOWN", null, null));
    }
}
