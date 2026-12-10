package com.medreport.report;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReportScheduleTest {
    private final ReportPlanService plans = new ReportPlanService(null, null, null, null);

    @Test void nextExecutionKeepsCalendarDayAndClampsShortMonths() {
        check("DAILY", 1, "2026-12-31T01:00", "2026-12-31T02:00");
        check("DAILY", 1, "2026-12-31T02:00", "2027-01-01T02:00");
        check("WEEKLY", 4, "2026-12-31T01:00", "2026-12-31T02:00");
        check("WEEKLY", 4, "2026-12-31T02:00", "2027-01-07T02:00");
        check("MONTHLY", 31, "2028-01-31T02:00", "2028-02-29T02:00");
        check("MONTHLY", 31, "2028-02-29T02:00", "2028-03-31T02:00");
        check("MONTHLY", 31, "2026-12-31T02:00", "2027-01-31T02:00");
    }

    private void check(String frequency, int day, String now, String expected) {
        assertEquals(LocalDateTime.parse(expected), plans.next(frequency, null, LocalTime.of(2, 0), LocalDateTime.parse(now), day));
    }
}
