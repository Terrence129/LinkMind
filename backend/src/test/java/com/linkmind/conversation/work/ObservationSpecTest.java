package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.InformationTime;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;

import static com.linkmind.conversation.work.ObservationCondition.Effect.*;
import static com.linkmind.conversation.work.ObservationSpec.Cadence.*;
import static com.linkmind.conversation.work.ObservationSpec.Operator.*;
import static org.junit.jupiter.api.Assertions.*;

class ObservationSpecTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OffsetDateTime END = OffsetDateTime.parse("2030-09-13T13:00Z");
    private static final ObservationSpec CHANGES = new ObservationSpec("a".repeat(64), CHANGE, null,
            1, DAILY, "02:30", "America/New_York", END, null, null);
    private static final ObservationSpec TWO = new ObservationSpec("b".repeat(64), GTE, "1.50",
            2, QUARTERLY, "08:00", "Asia/Shanghai", END, null, null);

    @Test void onlyAnExplicitBoundedScopeCanBeParsed() {
        var value = JSON.valueToTree(TWO).deepCopy();
        assertEquals(TWO, ObservationSpec.parse(value));
        assertTrue(ObservationSpec.valid(JSON.valueToTree(CHANGES)));
        for (String invalid : List.of("1e2", "NaN", "1.3%", "1".repeat(39), "0." + "1".repeat(25)))
            assertFalse(ObservationSpec.valid(value.deepCopy().asObject().put("threshold", invalid)));
        assertFalse(ObservationSpec.valid(value.deepCopy().asObject().put("threshold", 1.5)));
        assertFalse(ObservationSpec.valid(value.deepCopy().asObject().put("periods", -1)));
        assertFalse(ObservationSpec.valid(value.deepCopy().asObject().put("zone", "Europe/Unavailable")));
        assertFalse(ObservationSpec.valid(value.deepCopy().asObject().put("researchId", UUID.randomUUID().toString())));
        for (String field : List.of("owner", "purpose", "cost", "destination", "source", "rightsVersion", "command"))
            assertFalse(ObservationSpec.valid(value.deepCopy().asObject().put(field, "fake")));
        var schema = ObservationSpec.schema(JSON);
        assertFalse(schema.path("additionalProperties").asBoolean());
        assertEquals(schema.path("properties").size(), schema.path("required").size());
    }

    @Test void springGapRunsAtFirstValidMinuteAndAutumnOverlapRunsOnce() {
        var gap = CHANGES.next(OffsetDateTime.parse("2026-03-08T01:31-05:00"), day -> true);
        assertEquals(OffsetDateTime.parse("2026-03-08T03:00-04:00"), gap);
        var overlap = new ObservationSpec("a".repeat(64), CHANGE, null, 1, DAILY, "01:30",
                "America/New_York", END, null, null);
        var first = overlap.next(OffsetDateTime.parse("2026-11-01T01:00-04:00"), day -> true);
        assertEquals(OffsetDateTime.parse("2026-11-01T01:30-04:00"), first);
        assertEquals(OffsetDateTime.parse("2026-11-02T01:30-05:00"), overlap.next(first, day -> true));
    }

    @Test void quarterEndUsesTheLastOpenDayAndNeverReplaysPastSlots() {
        var last = TWO.next(OffsetDateTime.parse("2026-01-02T00:00Z"),
                day -> day.getDayOfWeek().getValue() < 6 && day.getDayOfMonth() < 30);
        assertEquals(OffsetDateTime.parse("2026-03-27T08:00+08:00"), last);
        assertEquals(OffsetDateTime.parse("2027-03-31T08:00+08:00"),
                TWO.next(OffsetDateTime.parse("2026-12-31T12:00Z"), day -> true));
        assertThrows(WorkView.WorkRejection.class, () -> TWO.next(last, day -> false));
        var monthly = new ObservationSpec("a".repeat(64), CHANGE, null, 1, MONTHLY, "01:30",
                "Asia/Singapore", END, null, null);
        assertEquals(OffsetDateTime.parse("2028-02-29T01:30+08:00"),
                monthly.next(OffsetDateTime.parse("2028-02-01T12:00Z"), day -> true));
    }

    @Test void periodCorrectionsDoNotExtendAStreakOrNotifyUnlessTheyMatter() {
        var prior = ObservationCondition.EMPTY.apply(TWO, fact(1,"2"), false);
        assertEquals(QUIET, prior.effect());
        var samePeriod = prior.condition().apply(TWO, fact(1,"3"), true);
        assertEquals(QUIET, samePeriod.effect());
        var hit = samePeriod.condition().apply(TWO, fact(2,"1.50"), false);
        assertEquals(CROSSED, hit.effect());
        var persisted = JSON.readValue(JSON.writeValueAsString(hit.condition()), ObservationCondition.class);
        assertEquals(QUIET, persisted.apply(TWO, fact(2,"1.500"), true).effect());
        assertEquals(QUIET, persisted.apply(TWO, fact(2,"3"), true).effect());
        var correction = persisted.apply(TWO, fact(1,"1"), true);
        assertEquals(CORRECTED, correction.effect());
        assertEquals(CROSSED, correction.condition().apply(TWO, fact(3,"2"), false).effect());
    }

    @Test void repeatUntilRecoveryAndMissingIsNotRecovery() {
        var one = new ObservationSpec("a".repeat(64), LT, "0", 1, DAILY, "10:00", "UTC", END, null, null);
        var hit = ObservationCondition.EMPTY.apply(one, fact(1,"-1"), false);
        assertEquals(CROSSED, hit.effect());
        var gap = hit.condition().apply(one, fact(2,null), false);
        assertEquals(GAP, gap.effect());
        var still = gap.condition().apply(one, fact(3,"-2"), false);
        assertEquals(QUIET, still.effect());
        var recovered = still.condition().apply(one, fact(4,"0"), false);
        assertEquals(QUIET, recovered.effect());
        assertEquals(CROSSED, recovered.condition().apply(one, fact(5,"-1"), false).effect());
    }

    @Test void repeatedMirrorsAreQuietWhileMaterialRestatementsAreVisible() {
        var first = ObservationCondition.EMPTY.apply(CHANGES, fact(1,"2"), false);
        assertEquals(CHANGED, first.effect());
        assertEquals(QUIET, first.condition().apply(CHANGES, fact(1,"2.00"), false).effect());
        assertEquals(CORRECTED, first.condition().apply(CHANGES, fact(1,"3"), true).effect());
    }

    static Fact fact(int day, String amount) {
        var date = LocalDate.of(2026,1,day);
        var instant = date.atStartOfDay(ZoneOffset.UTC).toInstant();
        var id = new UUID(1,2);
        return new Fact(new FactRef(id,day,"field","1"), new Subject(id,null,null,null,date),
                "fixture","earnings","local","1","issuer","parent","series", Map.of(),
                new Fact.Period(null,date,"instant",2026,null,null,null,"UTC",null,null),
                amount,amount,null,"CNY","CNY","1","+",0,List.of(),
                new InformationTime(instant,null,"UTC",instant,instant,instant,false,null),
                new Fact.Provenance("fixture","report","v1","row",null,null,"1",null),
                amount==null ? Quality.gap(Quality.Presence.MISSING,"missing") : Quality.available(),
                id,1,END.toInstant(),0L,List.of(),List.of());
    }
}
