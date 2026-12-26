package com.linkmind.conversation.work;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CalendarTriggerTest {
    private static final String JAN = "2028-01-31T07:25Z";

    private static OffsetDateTime at(String time) { return OffsetDateTime.parse(time); }

    private static WorkSchedule plan(String zone, String start, String rule, LocalDate... exceptions) {
        return new WorkSchedule(null,null,zone,List.of(new CalendarTrigger(start,rule,List.of(exceptions))),List.of());
    }

    @Test void invalidDaysAreOmittedAndLastDayIsAnExplicitChoice() {
        var jan = at(JAN);
        assertEquals(jan.plusMonths(2),plan("UTC",JAN,"FREQ=MONTHLY").next(jan));
        assertEquals(at("2028-02-29T07:25Z"),plan("UTC",JAN,"FREQ=MONTHLY;BYMONTHDAY=-1").next(jan));
        assertEquals(at("2028-04-30T07:25Z"),plan("UTC",JAN,"FREQ=MONTHLY;INTERVAL=3;BYMONTHDAY=-1").next(jan));
        var leap = at("2028-02-29T07:25Z");
        assertEquals(leap.plusYears(4),plan("UTC",leap.toString(),"FREQ=YEARLY").next(leap));
    }

    @Test void startWeekAndLocalCalendarSelectorsStayAnchored() {
        var jan = at(JAN);
        assertEquals(at("2028-02-04T07:25Z"),plan("UTC",JAN,"FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR").next(jan));
        assertEquals(jan.plusWeeks(2),plan("UTC",JAN,"FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,FR").next(jan.plusDays(4)));
        assertEquals(at("2028-02-25T07:25Z"),plan("UTC",JAN,"FREQ=MONTHLY;BYDAY=-1FR").next(jan));
        assertEquals(at("2028-04-28T07:25Z"),plan("UTC",JAN,
                "FREQ=MONTHLY;BYMONTH=1,4,7,10;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1").next(jan));
    }

    @Test void gapsDoNotConsumeCountButExcludedDatesDoAndOverlapDoesNotRepeat() {
        var start = at("2026-03-07T02:30-05:00");
        var spring = plan("America/New_York",start.toString(),"FREQ=DAILY;COUNT=3",LocalDate.of(2026,3,9));
        assertEquals(start,spring.next(start.minusMinutes(1)));
        assertEquals(at("2026-03-10T02:30-04:00"),spring.next(start));
        assertNull(spring.next(at("2026-03-10T02:30-04:00")));
        var fall = plan("America/New_York","2026-10-31T01:30-04:00","FREQ=DAILY");
        var first = at("2026-11-01T01:30-04:00");
        assertEquals(first,fall.next(first.minusDays(1)));
        assertEquals(at("2026-11-02T01:30-05:00"),fall.next(first));
        assertEquals(at("2026-11-02T01:30-05:00"),fall.next(at("2026-11-01T01:10-05:00")));
        var hourly = plan("America/New_York",first.toString(),"FREQ=HOURLY");
        assertEquals(at("2026-11-01T01:30-05:00"),hourly.next(first));
    }

    @Test void generatedOverlapsChooseFirstButAnExplicitAnchorRetainsItsInstant() {
        var before=at("2026-11-01T01:50-04:00");
        var second=at("2026-11-01T01:30-05:00");
        for (String start:List.of(second.toString(),"2026-11-01T06:30Z")) {
            var rule=plan("America/New_York",start,"FREQ=DAILY");
            assertEquals(second,rule.next(before.minusHours(1)));
            assertEquals(second,rule.next(before));
            assertEquals(second.plusDays(1),rule.next(second));
        }
        assertEquals(at("2026-11-01T01:30-04:00"),plan("America/New_York","2026-11-01T01:30",null)
                .next(before.minusHours(1)));
    }

    @Test void sameDayMoveRejectsAnExplicitGapExceptForLegacyCalendars() {
        var source=at("2026-03-08T03:30-04:00");
        var now=at("2026-03-08T01:00-05:00");
        var calendar=plan("America/New_York",source.toString(),null);
        assertThrows(WorkView.WorkRejection.class,()->calendar.move(source,"02:30",now));
        var legacy=WorkSchedule.of(List.of(7),"03:30","America/New_York");
        assertEquals(at("2026-03-08T03:00-04:00"),legacy.move(source,"02:30",now));
    }

    @Test void inclusiveLocalAndAbsoluteLimits() {
        var local = at("2028-01-31T07:25+08:00");
        for (String limit:List.of("20280201","20280131T232500Z")) {
            var rule=plan("Asia/Shanghai","2028-01-31T07:25","FREQ=DAILY;UNTIL="+limit);
            assertEquals(local.plusDays(1),rule.next(local));
            assertNull(rule.next(local.plusDays(1)));
        }
        var once=plan("Asia/Shanghai","2028-01-31T07:25:00",null);
        assertEquals(local,once.next(local.minusSeconds(1)));
        assertNull(once.next(local));
    }

    @Test void intervalJumpsOverDowntimeAndAnEntireExcludedDay() {
        var jan = at(JAN);
        var seconds=plan("UTC",JAN,"FREQ=SECONDLY;INTERVAL=10", LocalDate.of(2034,1,31));
        assertEquals(at("2034-02-01T00:00Z"), seconds.next(jan.plusYears(6)));
        assertEquals(jan.plusSeconds(20),seconds.next(jan.plusSeconds(19)));
        var minutes=plan("UTC",JAN,"FREQ=MINUTELY;INTERVAL=3;COUNT=2");
        assertEquals(jan.plusMinutes(3),minutes.next(jan.plusMinutes(1)));
        assertNull(minutes.next(jan.plusMinutes(3)));
    }

    @Test void sameInstantCoalescesAndMovingOncePreservesInterveningOccurrences() {
        var jan=at(JAN);
        var mixed=new WorkSchedule(null,null,"UTC",List.of(new CalendarTrigger(JAN,null,List.of()),
                new CalendarTrigger(JAN,"FREQ=DAILY;COUNT=3",List.of())),List.of());
        var now=jan.minusDays(1);
        assertEquals(jan,mixed.next(now));
        assertEquals(jan.plusDays(1),mixed.afterSlot(jan,jan));
        var later=mixed.moveSlot(jan,move(jan.plusHours(30)),now);
        assertEquals(jan.plusDays(1),later.next(now));
        assertEquals(jan.plusHours(30),later.next(jan.plusDays(1)));
        assertEquals(jan.plusDays(2),later.next(jan.plusHours(30)));
        var earlier = mixed.moveSlot(jan,move(jan.minusHours(2)),now);
        assertEquals(jan.minusHours(2),earlier.next(now));
        assertEquals(jan.plusDays(1),earlier.next(jan.minusHours(2)));
        var revised=earlier.moveSlot(jan.minusHours(2),move(jan.minusHours(1)),now);
        assertEquals(jan.minusHours(1),revised.next(now));
        assertEquals(jan.plusDays(1),revised.next(jan.minusHours(1)));
    }

    private static WorkSchedule.Change move(OffsetDateTime target) {
        return new WorkSchedule.Change(UUID.randomUUID(),1, WorkSchedule.Action.MOVE,null,null,null,null,target.toString(),null);
    }

    @Test void selectAnInstanceAndRejectCollisionsOrAChangedSlot() {
        var jan=at(JAN);
        var series=plan("UTC",JAN,"FREQ=DAILY;COUNT=4");
        var saved=new WorkSchedule.Saved(1,series,jan,false);
        var now=jan.minusMinutes(10);
        var skip=new WorkSchedule.Change(UUID.randomUUID(),2,WorkSchedule.Action.SKIP,null,null,null,null,null,jan.plusDays(2).toString());
        assertEquals(jan.plusDays(2),saved.selected(skip,now));
        var changed=series.moveSlot(saved.selected(skip,now),skip,now);
        assertEquals(jan,changed.next(now));
        assertEquals(jan.plusDays(3),changed.next(jan.plusDays(1)));
        var after=new WorkSchedule.Saved(2,changed,jan,false);
        assertThrows(WorkView.WorkRejection.class,()->after.selected(skip,now));
        assertThrows(WorkView.WorkRejection.class,()->series.moveSlot(jan,move(jan.plusDays(1)),now));
        assertThrows(WorkView.WorkRejection.class,()->series.moveSlot(jan,move(now),now));
    }

    @Test void limitModelCadenceAndAllowElapsedFixedReminders() {
        var plan=plan("UTC",JAN,"FREQ=SECONDLY;INTERVAL=15;COUNT=2");
        assertThrows(WorkView.WorkRejection.class,()->plan.checkCadence(false));
        assertDoesNotThrow(()->plan.checkCadence(true));
        assertDoesNotThrow(()->plan("UTC",JAN,"FREQ=SECONDLY;INTERVAL=60;UNTIL=20280202").checkCadence(false));
    }

    @Test void rejectMalformedOrUnboundedExpansionBeforeAnyWorkIsCreated() {
        for (String value:List.of("FREQ=SECONDLY;INTERVAL=9","FREQ=SECONDLY;BYHOUR=1",
                "FREQ=HOURLY;INTERVAL=0","FREQ=WEEKLY;BYMONTHDAY=8","FREQ=YEARLY;COUNT=2;UNTIL=20400201",
                "FREQ=MONTHLY;BYDAY=-1FR;COUNT=-1","FREQ=DAILY;FREQ=DAILY","FREQ=DAILY;BYSETPOS=1",
                "FREQ=MONTHLY;BYMONTHDAY=32","FREQ=MONTHLY;BYDAY=bad","FREQ=DAILY;BYHOUR=1,2,3"))
            assertThrows(WorkView.WorkRejection.class,()->plan("UTC",JAN,value).next(at(JAN)),value);
        for (String date:List.of("2026-03-08T02:30","2026-03-08T02:30-05:00","2026-02-30T01:00"))
            assertThrows(WorkView.WorkRejection.class,()->plan("America/New_York",date,null).next(at(JAN)),date);
        var json = new ObjectMapper();
        var args=json.readTree("""
                {"zone":"UTC","triggers":[{"start":"2099-01-01T11:00Z","rrule":null,"except":[]}]}
                """);
        assertTrue(WorkSchedule.from(args).isPresent());
        assertTrue(WorkSchedule.from(json.createObjectNode().put("zone","UTC").set("triggers",json.createArrayNode())).isPresent());
    }
}
