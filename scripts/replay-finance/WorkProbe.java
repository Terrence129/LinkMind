package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.Fact;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;

import static com.linkmind.finance.input.ContractProbe.*;
import static com.linkmind.conversation.work.ObservationSpec.*;
import static org.junit.jupiter.api.Assertions.*;

public final class WorkProbe {
    private static ObservationSpec spec(Cadence cadence,String zone,String time) {
        return new ObservationSpec("a".repeat(64),Operator.LT,"8",2,cadence,time,zone,
                OffsetDateTime.parse("2028-04-01T00:00:00Z"),null,null);
    }

    public static void run(JsonNode data) {
        checkCase("W3 crossings with gap and duplicate",()->{
            var condition=ObservationCondition.EMPTY;
            var transitions=new ArrayList<Integer>();
            var samples=data.at("/transition/samples");
            for (int i=0;i<samples.size();i++) {
                var sample=samples.get(i);
                ObjectNode fact=(ObjectNode)data.get("fact").deepCopy();
                var end=LocalDate.parse(sample.get(0).asString());
                var period=(ObjectNode)fact.get("period");
                period.put("start",end.withDayOfYear(1).toString()).put("end",end.toString()).put("fiscalYear",end.getYear());
                fact.put("scale","1").put("decimals",0);
                fact.set("raw",sample.get(1));
                fact.set("value",sample.get(1));
                if (sample.get(1).isNull()) fact.putObject("quality").put("presence","missing")
                        .put("reason","unreported").putArray("flags");
                var change=condition.apply(spec(Cadence.QUARTERLY,"UTC","09:00"),JSON.treeToValue(fact,Fact.class),false);
                if (change.effect()==ObservationCondition.Effect.CROSSED) transitions.add(i);
                condition=change.condition();
            }
            assertEquals(data.at("/transition/notifyAt"),JSON.valueToTree(transitions));
        });
        checkCase("W4 spring",()->{
            var plan=spec(Cadence.DAILY,"America/New_York","02:30");
            assertEquals(OffsetDateTime.parse("2026-03-08T03:00-04:00"),
                    plan.next(OffsetDateTime.parse("2026-03-08T01:55-05:00"),d->true));
        });
        checkCase("W4 fall once",()->{
            var plan=spec(Cadence.DAILY,"America/New_York","01:30");
            var first=plan.next(OffsetDateTime.parse("2026-11-01T00:15-04:00"),d->true);
            assertEquals(OffsetDateTime.parse("2026-11-01T01:30-04:00"),first);
            assertEquals(OffsetDateTime.parse("2026-11-02T01:30-05:00"),plan.next(first,d->true));
        });
        checkCase("W4 synthetic closure",()->{
            var plan=spec(Cadence.QUARTERLY,"Asia/Shanghai","09:00");
            assertEquals(OffsetDateTime.parse("2026-03-30T09:00+08:00"),
                    plan.next(OffsetDateTime.parse("2026-01-15T00:00Z"),
                            d->d.getDayOfWeek().getValue()<6 && !d.equals(LocalDate.of(2026,3,31))));
        });
    }
}
