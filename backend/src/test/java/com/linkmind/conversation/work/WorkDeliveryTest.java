package com.linkmind.conversation.work;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.*;

class WorkDeliveryTest {
    private static OffsetDateTime resumeAt(String start, String end, String now) {
        return new WorkDelivery.Window(start,end,"America/New_York",OffsetDateTime.parse(now)).recheck();
    }

    @Test void muteIncludesStartAndEndsExclusivelyAcrossMidnight() {
        assertNull(resumeAt("22:00","07:00","2026-01-04T21:59-05:00"));
        assertEquals(OffsetDateTime.parse("2026-01-05T07:00-05:00"),
                resumeAt("22:00","07:00","2026-01-04T22:00-05:00"));
        assertNull(resumeAt("22:00","07:00","2026-01-05T07:00-05:00"));
    }

    @Test void gapUsesFirstValidTimeAndOverlapNeverLeaksBetweenRepeatedHours() {
        assertEquals(OffsetDateTime.parse("2026-03-08T03:00-04:00"),
                resumeAt("21:00","02:30","2026-03-08T01:40-05:00"));
        var end = OffsetDateTime.parse("2026-11-01T01:45-05:00");
        for (var time : new String[]{"01:50-04:00","01:03-05:00","01:44-05:00"})
            assertEquals(end,resumeAt("01:15","01:45","2026-11-01T"+time));
        assertNull(resumeAt("01:15","01:45",end.toString()));
    }
}
