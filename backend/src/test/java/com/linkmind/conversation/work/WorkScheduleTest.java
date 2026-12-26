package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkScheduleTest {
    private static final String SINGAPORE = "Asia/Singapore";
    private static final List<Integer> DAILY = List.of(1,2,3,4,5,6,7);
    private static final List<Integer> WEEKDAYS = List.of(1,2,3,4,5);
    private static final String NEW_YORK = "America/New_York";

    @Test void advanceByLocalWeekdayAndCompareInstantsAcrossOffsets() {
        var schedule = WorkSchedule.of(WEEKDAYS, "09:00", SINGAPORE);
        assertEquals(WEEKDAYS, schedule.days());
        var friday = OffsetDateTime.parse("2026-12-11T09:00:00+08:00");
        assertEquals(friday, schedule.next(OffsetDateTime.parse("2026-12-11T00:59:59Z")));
        assertEquals(friday.plusDays(3), schedule.next(friday));
        assertEquals(friday.plusDays(3), schedule.next(friday.plusDays(2)));
        var weekly = WorkSchedule.of(List.of(5), "09:00", SINGAPORE);
        assertEquals(friday.plusWeeks(1), weekly.next(friday));
    }

    @Test void aGapUsesTheFirstValidMinuteAndAnOverlapDoesNotRepeat() {
        var spring = WorkSchedule.of(DAILY, "02:30", NEW_YORK);
        var afterGap = spring.next(OffsetDateTime.parse("2026-03-08T00:00:00-05:00"));
        assertEquals(OffsetDateTime.parse("2026-03-08T03:00:00-04:00"), afterGap);
        assertEquals(OffsetDateTime.parse("2026-03-09T02:30:00-04:00"), spring.next(afterGap));
        var autumn = WorkSchedule.of(DAILY, "01:30", NEW_YORK);
        var first = autumn.next(OffsetDateTime.parse("2026-11-01T00:00:00-04:00"));
        assertEquals(OffsetDateTime.parse("2026-11-01T01:30:00-04:00"), first);
        assertEquals(OffsetDateTime.parse("2026-11-02T01:30:00-05:00"), autumn.next(first));
    }

    @Test void movingEarlierConsumesTheOriginalSlotAndSkipsMissedDays() {
        var schedule = WorkSchedule.of(DAILY, "09:00", SINGAPORE);
        var now = OffsetDateTime.parse("2026-12-11T07:10:00+08:00");
        var slot = schedule.next(now);
        var moved = schedule.move(slot, "08:00", now);
        assertEquals(slot.minusHours(1), moved);
        assertEquals(slot.plusDays(1), schedule.afterSlot(moved,moved.plusSeconds(1)));
        assertEquals(slot.plusDays(1), schedule.afterSlot(slot,now));
        assertEquals(slot.plusDays(4), schedule.afterSlot(slot,slot.plusDays(3)));
        assertThrows(WorkView.WorkRejection.class, () -> schedule.move(slot,"06:00",now));
    }

    @Test void onlyIdleCurrentOccurrencesWakeTheWorker() {
        var slot = OffsetDateTime.parse("2026-12-11T09:00+08:00");
        var saved = new WorkSchedule.Saved(1, 127, "09:00", SINGAPORE, slot);
        var idle = work("WAITING",null);
        assertEquals("TRIGGERED", saved.outcome(idle,slot.plusSeconds(2)));
        assertEquals("QUESTION", saved.outcome(work("WAITING","Which account?"),slot));
        assertEquals("BUSY", saved.outcome(work("ACTIVE",null),slot));
        assertEquals("MISSED", saved.outcome(idle,slot.plusMinutes(2)));
        assertEquals(slot, saved.view(idle,null).nextAt());
        for (String state : List.of("PAUSED","WITHDRAWN","COMPLETED"))
            assertNull(saved.view(work(state,null),null).nextAt());
    }

    @Test void rejectMalformedSchedulesBeforeSavingAnyWork() {
        for (List<Integer> days : List.of(List.<Integer>of(),List.of(0),List.of(1,1),List.of(8)))
            assertThrows(WorkView.WorkRejection.class, () -> WorkSchedule.of(days,"09:00", SINGAPORE));
        for (String time : List.of("9:00","09:00:00","96:26","24:00","09:30Z"))
            assertThrows(WorkView.WorkRejection.class, () -> WorkSchedule.of(DAILY,time,SINGAPORE));
        assertThrows(WorkView.WorkRejection.class, () -> WorkSchedule.of(DAILY,"09:00","EST+1"));
    }

    @Test void requireExplicitRecurringToolsInOwnerWebAndKeepWorkersOut() {
        var json = new ObjectMapper();
        var tools = new WorkTools(json);
        var args = json.readTree("""
                {"title":"Check","goal":"Review changes","days":[1,2,3,4,5],"time":"10:00","zone":"Asia/Singapore"}
                """);
        assertTrue(tools.valid(WorkTools.RECURRING,args));
        assertFalse(tools.valid(WorkTools.ACCEPT,args));
        var fixed = json.createObjectNode().setAll((tools.jackson.databind.node.ObjectNode) args);
        assertTrue(tools.valid(WorkTools.RECURRING,fixed.put("fixedText","早上好")));
        assertTrue(tools.valid(WorkTools.RECURRING,fixed.putNull("fixedText")));
        assertFalse(tools.valid(WorkTools.RECURRING,fixed.put("fixedText"," ")));
        assertFalse(tools.valid(WorkTools.RECURRING,fixed.put("fixedText","x".repeat(2001))));
        assertFalse(tools.valid(WorkTools.RECURRING,fixed.putNull("fixedText").put("target","another group")));
        for (String name : List.of(WorkTools.RECURRING,WorkTools.CHANGE_SCHEDULE)) {
            assertTrue(tools.find("MAIN",name).isPresent());
            assertTrue(tools.find("CHAT",name).isPresent());
            for (String entry : List.of("WORKER","EXTERNAL")) assertTrue(tools.find(entry,name).isEmpty());
        }
        var invalid = json.createObjectNode().setAll((tools.jackson.databind.node.ObjectNode) args);
        invalid.putArray("days").add("1");
        assertFalse(tools.valid(WorkTools.RECURRING,invalid));
        var cancel = json.readTree("""
            {"workId":"4072d84d-d059-40f7-a019-df26457fa785","version":1,"action":"CANCEL","days":null,"time":null,"zone":null}
            """);
        assertTrue(tools.valid(WorkTools.CHANGE_SCHEDULE,cancel));
        assertFalse(tools.valid(WorkTools.CHANGE_SCHEDULE,args));
    }

    @Test void ordinaryChatsNeedNoHistoryQueryAndScheduleSummariesUseTheLoadedRecord() {
        var json = new ObjectMapper();
        // Missing collaborators make any extra database lookup fail.
        var context = new WorkContext(null, null, null, json, null);
        for (String entry : List.of("CHAT", "EXTERNAL")) {
            var scope = new AgentTool.Scope(null,entry,1,false,true,false);
            assertEquals("",context.instructions(scope,Optional.empty()));
        }
        var search = new WorkSearch(null,json);
        var summary = search.summary(work("WAITING",null));
        assertEquals("09:00",summary.path("schedule").path("time").asString());
        assertEquals(SINGAPORE,summary.path("schedule").path("zone").asString());
        assertTrue(search.summary(work("PAUSED",null)).path("schedule").path("nextAt").isNull());
    }

    private static WorkAccess.Item work(String state, String question) {
        return new WorkAccess.Item(UUID.randomUUID(),null,null,"", "",1,1,state,question,null,null,null,
                null,null,null,null,null,null,null,1L,127,"09:00",SINGAPORE,null,UUID.randomUUID(),2,"revision",1,"OWNER_WEB",null,null,null,false,
                new WorkSchedule(127,"09:00",SINGAPORE).calendar(),false);
    }
}
