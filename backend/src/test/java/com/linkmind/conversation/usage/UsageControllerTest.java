package com.linkmind.conversation.usage;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;

import static com.linkmind.conversation.usage.UsageController.window;
import static org.junit.jupiter.api.Assertions.*;

class UsageControllerTest {
    @Test void includesTheLastLocalDayAndExcludesNextMidnight() {
        var from = LocalDate.of(2026, 12, 1);
        var range = window("owner", from, from.plusDays(30), "Asia/Singapore", "WORKER");
        assertEquals("owner", range.owner());
        assertEquals("WORKER", range.entry());
        assertEquals(OffsetDateTime.parse("2026-12-01T00:00:00+08:00"), range.start());
        assertEquals(OffsetDateTime.parse("2027-01-01T00:00:00+08:00"), range.end());
    }

    @Test void localDaysCanSpan23Or25Hours() {
        var gap = LocalDate.of(2026, 3, 8);
        var overlap = LocalDate.of(2026, 11, 1);
        var march = window("a", gap, gap, "America/New_York", "");
        var november = window("a", overlap, overlap, "America/New_York", "");
        assertEquals(Duration.ofHours(23), Duration.between(march.start(), march.end()));
        assertEquals(Duration.ofHours(25), Duration.between(november.start(), november.end()));
    }

    @Test void invalidBoundsCannotFallBackToUnfilteredQueries() {
        var day = LocalDate.of(2026, 12, 13);
        assertThrows(ResponseStatusException.class, () -> window("a", day, day.minusDays(1), "UTC", ""));
        assertThrows(ResponseStatusException.class, () -> window("a", day, day.plusDays(31), "UTC", ""));
        assertThrows(ResponseStatusException.class, () -> window("a", day, day, "Unknown", ""));
        assertThrows(ResponseStatusException.class, () -> window("a", day, day, "UTC", "other"));
    }
}
