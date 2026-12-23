package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioExposure.*;
import com.linkmind.finance.portfolio.PortfolioPerformance.*;
import com.linkmind.finance.portfolio.PortfolioScenario;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class PortfolioProjectionTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final UUID CN=new UUID(0,1), HK=new UUID(0,2), VERSION=new UUID(0,3);
    private static final String MARKER="private-marker-do-not-export";
    private static final OffsetDateTime TIME=OffsetDateTime.parse("2026-06-10T10:00:00+08:00");
    private static final Instant START=TIME.toInstant(), ANCHOR=START.minusSeconds(86400);
    private static final Market B0=market(START,100,"0.90",Delay.realtime);
    private static final Market B1=market(START.plusSeconds(300),102,"0.91",Delay.realtime);

    private static Market market(Instant at,int price,String fx,Delay delay) {
        var tick=new Tick(MARKER,at,at,"Asia/Hong_Kong","regular",delay);
        return new Market(at,List.of(new Quote(CN,"CNY",valueOf(100),ONE,ANCHOR,tick),
                new Quote(HK,"HKD",valueOf(price),ONE,ANCHOR,tick)),
                List.of(new Fx("HKD","CNY",new BigDecimal(fx),tick)),List.of());
    }

    private static PortfolioScenario scenario(long quantity) {
        var p=new Portfolio(VERSION,START,"CNY",List.of(
                new Position(CN,Kind.security,CN,"XSHG",valueOf(quantity),null,"CNY",ANCHOR,valueOf(31877)),
                new Position(HK,Kind.security,HK,"XHKG",valueOf(quantity),null,"HKD",ANCHOR,null)));
        return new PortfolioScenario(p,B0,List.of());
    }

    private static ResultLink link(int rev,String state,boolean active) {
        return new ResultLink(new UUID(1,rev),"a".repeat(64),new UUID(2,rev),new UUID(3,1),rev,rev,
                active ? rev : rev+1,state,active,2,"rights",TIME.plusHours(1),TIME.plusSeconds(15));
    }

    private static Projection display(PortfolioScenario scenario,Market previous,int revision,String status) {
        var result=PortfolioProjection.project(scenario,previous,link(revision,status,true),new UUID(4,1),true,false);
        assertNotNull(result.plan());
        assertEquals(result.plan(),ResultPlan.validate(JSON.writeValueAsString(result.plan()),result));
        return result;
    }

    private static Map<String,String> row(Projection p,String label) {
        return p.datasets().get("weights").rows().stream().map(Projection.Row::cells)
                .filter(r->label.equals(r.get("market"))).findFirst().orElseThrow();
    }

    @Test void sameRevisionDeterminesTextTablePlanAndControlState() {
        var s=scenario(10);
        var first=display(s,null,1,"base");
        assertEquals("0.4737",row(first,"港股").get("baseWeight"));
        assertTrue(first.summaryMarkdown().contains("47.37%"));
        assertTrue(first.sourceLabels().stream().anyMatch(x->x.contains("正常时段") && x.contains("10:00:00")));
        var active=PortfolioProjection.apply(s,Map.of("price_XHKG","0.10"));
        var second=display(active,null,2,"scenario");
        assertTrue(second.summaryMarkdown().contains("港股价格 +10.00%"));
        assertTrue(second.summaryMarkdown().contains("汇率不变"));
        assertTrue(second.summaryMarkdown().contains("+4.74%"));
        assertEquals("0.4975",row(second,"港股").get("scenarioWeight"));
        assertEquals("0.4737",row(second,"港股").get("baseWeight"));
        assertTrue(second.controls().stream().anyMatch(c->c.id().equals("price_XHKG") && c.value().equals("0.1000")));
        assertTrue(second.controls().contains(Projection.Control.action("end")));
        var ended=display(active.end(),null,3,"ended");
        assertTrue(ended.summaryMarkdown().contains("已结束模拟"));
        assertEquals("0.4737",row(ended,"港股").get("baseWeight"));
        assertFalse(ended.controls().contains(Projection.Control.action("end")));
        var updated=display(active.end().refresh(s.portfolio(),B1,null,true).head(),B0,4,"base");
        assertEquals("0.4814",row(updated,"港股").get("currentWeight"));
        assertTrue(updated.summaryMarkdown().contains("+1.48%"));
        assertEquals(5,updated.asOf().getMinute());
        assertFalse(updated.summaryMarkdown().contains("模拟"));
    }

    @Test void financialSizeAndSourceNeverAffectHiddenProjectionOrExport() {
        var inputs=Map.of("price_XHKG","0.10");
        var small=PortfolioProjection.apply(scenario(10),inputs);
        var large=PortfolioProjection.apply(scenario(70),inputs);
        var link=link(2,"scenario",true);
        var base=new UUID(4,1);
        for (boolean output:List.of(false,true)) {
            var first=PortfolioProjection.project(small,null,link,base,!output,output);
            var other=PortfolioProjection.project(large,null,link,base,!output,output);
            assertTrue(first.hidden());
            var wire=JSON.writeValueAsString(first);
            assertEquals(wire,JSON.writeValueAsString(other));
            for (var privateField:List.of(MARKER,"31877",CN.toString(),HK.toString(),VERSION.toString(),"1990",
                    "1900","amount","cost","positionId","cashPerShare","multiplier"))
                assertFalse(wire.contains(privateField));
            for (var data:first.datasets().values())
                for (var c:data.columns()) if (c.kind().equals("decimal")) assertEquals("percent2",c.format());
            if (output) {
                assertTrue(first.controls().isEmpty());
                assertNull(first.plan());
            }
        }
        var revealed=PortfolioProjection.project(small,null,link,base,false,false);
        assertFalse(revealed.hidden());
        assertEquals("990.00",row(revealed,"港股").get("amount"));
        assertTrue(revealed.summaryMarkdown().contains("1990.00 CNY"));
        assertFalse(PortfolioProjection.basis(small).contains(MARKER));
    }

    @Test void pastScenarioKeepsAssumptionsButCannotBeChanged() {
        var s=PortfolioProjection.apply(scenario(10),Map.of("fx_HKD","0.1"));
        var historical=PortfolioProjection.project(s,null,link(2,"ended",false),new UUID(4,1),true,false);
        assertTrue(historical.summaryMarkdown().contains("历史模拟（已结束）"));
        assertTrue(historical.summaryMarkdown().contains("HKD汇率"));
        assertFalse(historical.summaryMarkdown().contains("汇率不变"));
        assertEquals(List.of(Projection.Control.action("hide")),historical.controls());
        assertThrows(IllegalArgumentException.class,()->PortfolioProjection.project(s,null,link(2,"expired",false),
                new UUID(4,1),true,false));
    }

    @Test void onlyOfferedRelativeFactorsAndExactDecimalStepsAreAccepted() {
        var s=scenario(10);
        assertEquals("0.0474",PortfolioProjection.apply(s,Map.of("quantity_XHKG","0.10")).hidden(null).change());
        for (var id:List.of("cash_CNY","price_OTHER","price_XNYS","amount","end","constructor"))
            assertThrows(IllegalArgumentException.class,()->PortfolioProjection.apply(s,Map.of(id,"0.1")));
        for (var text:List.of("-1.0001","10.1","0.12345","1e-1","+0.10","NaN","0.10%","0x01",""))
            assertThrows(IllegalArgumentException.class,()->PortfolioProjection.apply(s,Map.of("price_XHKG",text)));
        assertThrows(IllegalArgumentException.class,()->PortfolioProjection.apply(s,Map.of("fx_HKD","-1")));
    }

    @Test void missingFxCannotPresentACompletedPortfolioAndUnknownTimeDoesNotBecomeRealtime() {
        var gap=new PortfolioScenario(scenario(10).portfolio(),new Market(START,B0.quotes(),List.of(),List.of()),List.of());
        var view=PortfolioProjection.project(gap,null,link(1,"base",true),new UUID(4,1),true,false);
        assertTrue(view.summaryMarkdown().contains("1/2"));
        assertTrue(view.datasets().isEmpty());
        assertFalse(view.controls().contains(Projection.Control.action("apply")));
        var unknown=new PortfolioScenario(scenario(10).portfolio(),market(START,100,"0.9",Delay.unknown),List.of());
        assertEquals("时效未知",display(unknown,null,1,"base").freshness());
    }

    @Test void keepShowsAnIndependentComparisonWithoutChangingCurrentSimulationOrOwnership() {
        var inputs=Map.of("price_XHKG","0.10");
        var small=PortfolioProjection.apply(scenario(10),inputs);
        var large=PortfolioProjection.apply(scenario(70),inputs);
        var head=display(small,null,2,"scenario");
        var keep=PortfolioProjection.inspected(head,small,B1);
        assertEquals(head.link(),keep.link());
        assertEquals(head.baseRef(),keep.baseRef());
        assertEquals(head.asOf(),keep.asOf());
        assertEquals(head.controls(),keep.controls());
        assertEquals(head.datasets(),keep.datasets());
        assertEquals(head.plan(),keep.plan());
        assertTrue(keep.summaryMarkdown().contains("+4.74%"));
        assertTrue(keep.summaryMarkdown().contains("10:05:00"));
        assertTrue(keep.summaryMarkdown().contains("未套用模拟，较原基准约 +1.48%"));
        assertFalse(keep.summaryMarkdown().contains("1928"));
        assertFalse(JSON.writeValueAsString(keep).contains(MARKER));
        var magnified=PortfolioProjection.inspected(display(large,null,2,"scenario"),large,B1);
        assertEquals(JSON.writeValueAsString(keep),JSON.writeValueAsString(magnified));
        assertThrows(IllegalArgumentException.class,()->PortfolioProjection.inspected(head,small,B0));
        assertThrows(IllegalArgumentException.class,()->PortfolioProjection.inspected(head,small,
                new Market(B1.asOf(),B1.quotes(),List.of(),List.of())));
    }

    @Test void largerAllocationsUseOnlyRoundedRatiosForOrderingAndChartGeometry() {
        var positions=new ArrayList<>(scenario(10).portfolio().positions());
        positions.add(new Position(new UUID(0,4),Kind.cash,null,null,null,valueOf(2000),"CNY",null,null));
        positions.add(new Position(new UUID(0,5),Kind.liability,null,null,null,valueOf(50),"CNY",null,null));
        var s=new PortfolioScenario(new Portfolio(VERSION,START,"CNY",positions),B0,List.of());
        var p=display(s,null,1,"base");
        var chart=p.plan().get("nodes").values().stream().filter(n->"chart".equals(n.path("kind").asString()))
                .findFirst().orElseThrow();
        assertEquals("bar",chart.get("mark").asString());
        assertEquals("baseWeight",chart.get("y").asString());
        var rows=p.datasets().get("weights").rows();
        assertEquals("现金",rows.getFirst().cells().get("market"));
        assertEquals("负债",rows.getLast().cells().get("market"));
        assertEquals("-0.0130",rows.getLast().cells().get("baseWeight"));
        assertTrue(p.controls().stream().anyMatch(c->c.id().equals("cash_CNY")));
    }

    @Test void localHistoryAndFundSupplementShowOnlyRatesAndCoverage() {
        var ledger=List.of(new Entry(START.minusSeconds(365*86400L),Flow.opening,valueOf(100),"CNY",null,null),
                new Entry(START,Flow.closing,valueOf(110),"CNY",null,null));
        var fund=new Fund(HK,ANCHOR,List.of(new Part(CN,new BigDecimal("0.5"))));
        var p=new Portfolio(VERSION,START,"CNY",scenario(10).portfolio().positions(),ledger,List.of(fund));
        var result=display(new PortfolioScenario(p,B0,List.of()),null,1,"base");
        assertTrue(result.summaryMarkdown().contains("本人流水重建"));
        assertTrue(result.summaryMarkdown().contains("未覆盖部分单列"));
        assertTrue(result.summaryMarkdown().contains("+10.00%"));
        assertEquals(2,result.datasets().get("exposure").rows().size());
        assertFalse(JSON.writeValueAsString(result).contains(HK.toString()));
    }
}
