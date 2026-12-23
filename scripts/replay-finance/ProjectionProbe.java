package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ProtocolProbe;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import com.linkmind.finance.portfolio.PortfolioScenario;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

import static com.linkmind.finance.input.ContractProbe.*;
import static org.junit.jupiter.api.Assertions.*;

/** Supply the same opaque identifiers to both runs. Any byte-level semantic difference needs review. */
public final class ProjectionProbe {
    private static String percent(String value) {
        return new BigDecimal(value).movePointRight(2).setScale(2).toPlainString()+"%";
    }

    private static Projection project(List<PortfolioScenario> scenarios,int index,boolean hidden,boolean output) {
        var now=OffsetDateTime.parse("2026-06-10T10:06:00+08:00");
        var link=new ResultLink(new UUID(1,index),"a".repeat(64),new UUID(2,index),new UUID(3,1),
                index+1,index+1,index+1,List.of("base","scenario","ended","base").get(index),true,
                3,"rights",now.plusMinutes(2),now.plusSeconds(15));
        return PortfolioProjection.project(scenarios.get(index),index==3?scenarios.getFirst().base():null,link,
                new UUID(4,index==3?1:0),hidden,output);
    }

    private static void verify(Projection projection,JsonNode expected,int index) {
        assertTrue(projection.hidden());
        assertEquals(1,projection.schemaVersion());
        assertEquals(3,projection.sourceLabels().size());
        assertEquals("本人快照",projection.freshness());
        assertEquals(Set.of("weights"),projection.datasets().keySet());
        var weights=projection.datasets().get("weights");
        var columns=new HashSet<>(Set.of("market","baseWeight"));
        if (index==1) columns.add("scenarioWeight");
        if (index==3) columns.add("currentWeight");
        assertEquals(columns.size(),weights.columns().size());
        for (var column:weights.columns()) {
            assertTrue(columns.contains(column.id()));
            if (column.id().equals("market")) assertEquals("text",column.kind());
            else {
                assertEquals("ratio",column.unit());
                assertEquals("percent2",column.format());
            }
        }
        assertEquals(2,weights.rows().size());
        var labels=new HashSet<>(Set.of("沪市","港股"));
        for (var row:weights.rows()) {
            assertEquals(columns,row.cells().keySet());
            String label=row.cells().get("market");
            assertTrue(labels.remove(label));
            String key=label.equals("港股")?"hk":"local";
            for (var col:columns) if (!col.equals("market"))
                assertEquals(expected.get(col.equals("baseWeight")?0:index).get(key).asString(),row.cells().get(col));
            assertTrue(projection.summaryMarkdown().contains(percent(expected.get(index).get(key).asString())));
        }
        assertTrue(labels.isEmpty());
        if (index==1 || index==3)
            assertTrue(projection.summaryMarkdown().contains(percent(expected.get(index).get("change").asString())));
        for (var control:projection.controls())
            if (!control.kind().equals("action")) assertEquals("ratio",control.unit());
    }

    public static void run(JsonNode data,List<PortfolioScenario> a,List<PortfolioScenario> b) {
        var samples=JSON.createObjectNode();
        var views=samples.putObject("views");
        var original=views.putArray("P7");
        var scaled=views.putArray("P8");
        var outputs=samples.putArray("outputs");
        for (int i=0;i<4;i++) {
            var projection=ProtocolProbe.validateHidden(project(a,i,true,false));
            if (i==1) ProtocolProbe.mutations(projection);
            original.add(JSON.valueToTree(projection));
            scaled.add(JSON.valueToTree(ProtocolProbe.validateHidden(project(b,i,true,false))));
            assertEquals(JSON.valueToTree(projection),JSON.valueToTree(project(b,i,true,false)));
            verify(projection,data.get("rounds"),i);
            assertNotNull(projection.plan());
            assertNotNull(ResultPlan.validate(projection.plan().toString(),projection));
            assertEquals(i==1,projection.controls().stream().anyMatch(c->"end".equals(c.id()) && c.enabled()));
            var export=project(a,i,false,true);
            var output=ProtocolProbe.output(export);
            assertEquals(output,ProtocolProbe.output(project(b,i,false,true)));
            outputs.add(output);
            assertEquals(JSON.valueToTree(export),JSON.valueToTree(project(b,i,false,true)));
            verify(export,data.get("rounds"),i);
            assertEquals(projection.summaryMarkdown(),export.summaryMarkdown());
            assertEquals(projection.datasets(),export.datasets());
            assertTrue(export.controls().isEmpty());
            assertNull(export.plan());
        }
        var explicit=project(a,0,false,false);
        assertFalse(explicit.hidden());
        assertNotEquals(explicit.datasets(),project(b,0,false,false).datasets());
        String id=project(a,1,true,false).controls().stream().filter(c->"港股价格变化".equals(c.label()))
                .findFirst().orElseThrow().id();
        assertEquals(a.get(1).hidden(null),PortfolioProjection.apply(a.get(0),Map.of(id,"0.10")).hidden(null));
        for (var bad:List.of("1e9","0.10001","-1.01","NaN","0.10%"))
            assertThrows(IllegalArgumentException.class,()->PortfolioProjection.apply(a.getFirst(),Map.of(id,bad)));
        System.out.println(JSON.writeValueAsString(samples));
    }
}
