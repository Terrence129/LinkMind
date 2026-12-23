package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import com.linkmind.finance.calculation.*;
import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.Quality;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CalculationProjectionTest {
    private static final String MARKER="restricted-local-marker";
    private static final LocalDate DATE=LocalDate.of(2025,12,31);
    private static final Instant AS_OF=Instant.parse("2025-12-31T20:00:00Z");
    private static final Operand.Period BASE=new Operand.Period(DATE,DATE,2025,4,"instant");
    private static final UUID REF=UUID.randomUUID();
    private static final JsonMapper JSON=JsonMapper.builder().build();

    private static ResultLink link(boolean active,String status) {
        return new ResultLink(UUID.randomUUID(),"a".repeat(64),UUID.randomUUID(),UUID.randomUUID(),
                1,1,active?1:2,status,active,1,"epoch",AS_OF.plusSeconds(1200).atOffset(ZoneOffset.UTC),
                AS_OF.plusSeconds(15).atOffset(ZoneOffset.UTC));
    }

    private static Operand literal(String key,String value,String unit) {
        var period=key.equals("fcff1")?new Operand.Period(DATE.plusDays(1),DATE.plusYears(1),2026,4,"forecast"):BASE;
        var q=new Operand.Quantity(value,unit,unit.equals("money")?"USD":null,1,period,
                key.equals("fcff1")?"fcff":key,MARKER,"consolidated",MARKER);
        return new Operand(key,null,null,new Operand.Literal(q,Operand.Author.assistant,"<script>"+MARKER));
    }

    private static CalcInput sample() {
        return new CalcInput("dcf","2",List.of(literal("wacc","0.10","ratio"),literal("growth","0","ratio"),
                literal("stable","1","number"),literal("fcff1","100","money")),List.of());
    }

    private static Projection view(CalcInput input,ResultLink link) {
        var result=Calculations.evaluate(input,VerifiedFacts.empty());
        return CalculationProjection.project(input,result,link,REF,AS_OF);
    }

    @Test void summaryTableAndDetailReferToTheSameRevisionAndNoRawFields() {
        var input=sample();
        var result=Calculations.evaluate(input,VerifiedFacts.empty());
        var projection=CalculationProjection.project(input,result,link(true,"base"),REF,AS_OF);
        assertEquals(1,projection.schemaVersion());
        assertFalse(projection.hidden());
        assertNull(projection.copyText());
        assertTrue(projection.summaryMarkdown().contains("1000.00 USD"));
        assertTrue(projection.summaryMarkdown().contains("90.91%"));
        assertTrue(projection.summaryMarkdown().contains("10.00%"));
        assertTrue(projection.summaryMarkdown().contains("833.33 USD 至 1250.00 USD"));
        assertTrue(projection.summaryMarkdown().contains("两项影响相当"));
        var grid=projection.datasets().get("sensitivity");
        assertEquals(3,grid.rows().size());
        assertEquals(4,grid.columns().size());
        assertEquals(new Projection.CurrentCell("rate1","growth1"),grid.currentCell());
        assertFalse(JSON.valueToTree(projection).at("/datasets/metrics0").has("currentCell"));
        var baseline=grid.rows().get(1);
        assertEquals("1000.00",baseline.cells().get("growth1"));
        // One explicit year. (100 + 101 / 0.09) / 1.10 at the +100 bp growth cell.
        assertEquals("1111.11",baseline.cells().get("growth2"));
        assertNotNull(projection.plan());
        assertEquals(projection.plan(),ResultPlan.validate(projection.plan().toString(),projection));
        assertFalse(JSON.writeValueAsString(projection).contains(MARKER));
        for (var e:projection.evidence()) {
            var detail=CalculationProjection.detail(result,e.id()).orElseThrow();
            assertFalse(JSON.writeValueAsString(detail).contains(MARKER));
            assertFalse(JSON.writeValueAsString(detail).contains("<script>"));
        }
        assertTrue(CalculationProjection.detail(result,"input.fcff1").isEmpty());
        assertTrue(CalculationProjection.detail(result,"../../raw").isEmpty());
    }

    private static Projection.Detail cell(CalcInput input,VerifiedFacts facts,int r,int g) {
        var graph=Calculations.evaluate(input,facts);
        var result=new CalcResult(graph.nodes().reversed(),graph.notes());
        var projection=CalculationProjection.project(input,result,link(true,"base"),REF,AS_OF);
        var row=projection.datasets().get("sensitivity").rows().get(r);
        var key=row.evidence().get("growth"+g);
        return CalculationProjection.detail(result,key).orElseThrow();
    }

    @Test void cellUsesItsOwnShiftsAndTheCurrentRevisionWithoutChangingTheBase() {
        var input=sample();
        var detail=cell(input,VerifiedFacts.empty(),2,1);
        var rows=detail.breakdown().rows();
        assertEquals("逐年现金流与终值 · USD",detail.breakdown().title());
        assertTrue(rows.getFirst().text().contains("折现率 11.00% · 由 10.00% 调整 · 助手假设"));
        assertEquals("第 1 年 · 2026-12-31 · 助手假设",rows.get(1).label());
        assertTrue(rows.get(1).text().contains("企业自由现金流 100.00"));
        assertTrue(rows.get(1).text().contains("折现因子 0.9009009009 · 现值 90.09"));
        assertTrue(rows.getLast().text().startsWith("909.09"));
        var changed=CalculationProjection.change(input,Map.of("wacc","0.12","growth","0.02"));
        var applied=cell(changed,VerifiedFacts.empty(),0,2).breakdown().rows();
        assertTrue(applied.getFirst().text().contains("折现率 11.00% · 由 12.00% 调整 · 本人输入"));
        assertTrue(applied.getFirst().text().contains("永续增长率 3.00%"));
        assertTrue(applied.get(3).text().startsWith("103.00"));
        assertTrue(cell(input,VerifiedFacts.empty(),1,1).breakdown().rows().getLast().text().startsWith("1000.00"));
        var invalid=CalculationProjection.change(input,Map.of("growth","0.10"));
        assertNull(cell(invalid,VerifiedFacts.empty(),1,1).breakdown());
    }

    @Test void fixedSteadyFlowEquityForecastPreservesDatesSourcesAndScale() {
        var ref=new FactRef(UUID.randomUUID(),1,MARKER,"1");
        var first=new Operand.Quantity("0.125","money","USD",1000,
                new Operand.Period(DATE.plusDays(1),DATE.plusYears(1),2026,4,"forecast"),
                "fcfe",MARKER,"consolidated",MARKER);
        var next=new Operand.Quantity("0.15","money","USD",1000,
                new Operand.Period(DATE.plusYears(1).plusDays(1),DATE.plusYears(2),2027,4,"forecast"),
                "fcfe",MARKER,"consolidated",MARKER);
        var facts=new VerifiedFacts(Map.of(ref,new VerifiedFacts.Entry(first,Quality.available())),Map.of());
        var input=new CalcInput("dcf","2",List.of(literal("costOfEquity","0.10","ratio"),
                literal("growth","0","ratio"),literal("stable","1","number"),
                new Operand("fcfe1",ref,null,null),
                new Operand("stableNext",null,null,new Operand.Literal(next,Operand.Author.user,MARKER))),List.of());
        var detail=cell(input,facts,1,2);
        var rows=detail.breakdown().rows();
        assertTrue(rows.get(1).label().contains("获准的证据字段"));
        assertTrue(rows.get(1).text().contains("股东自由现金流 125.00"));
        assertEquals("150.00 · 2027-12-31 · 本人输入 · 固定输入",rows.get(3).text());
        assertEquals("1666.67 · 折至估值日 1515.15",rows.get(4).text());
        assertEquals("股权价值",rows.getLast().label());
        assertFalse(JSON.writeValueAsString(detail).contains(MARKER));
        assertFalse(JSON.writeValueAsString(detail).contains(ref.documentId().toString()));
    }

    @Test void previewsReplaceAssumptionsDoNotCompoundAndRetainOtherInputs() {
        var original=sample();
        var first=CalculationProjection.change(original,Map.of("wacc","0.12"));
        var second=CalculationProjection.change(first,Map.of("growth","0.02"));
        assertEquals(second,CalculationProjection.change(second,Map.of("growth","0.0200")));
        assertTrue(original.scenario().isEmpty());
        assertEquals(2,second.scenario().size());
        assertTrue(second.scenario().stream().allMatch(o->o.literal().author()==Operand.Author.user));
        var projection=view(second,link(true,"scenario"));
        assertTrue(projection.summaryMarkdown().contains("12.00%"));
        assertTrue(projection.summaryMarkdown().contains("2.00%"));
        assertEquals(List.of("wacc","growth","apply","end"),projection.controls().stream().map(Projection.Control::id).toList());
        assertEquals("0.0001",projection.controls().getFirst().step());
        var prior=view(second,link(false,"ended"));
        assertTrue(prior.controls().isEmpty());
        assertTrue(prior.summaryMarkdown().contains("历史模拟已结束"));
        assertTrue(prior.summaryMarkdown().contains("12.00%"));
        assertThrows(IllegalArgumentException.class,()->view(second,link(false,"expired")));
    }

    @Test void invalidCellsCarryReasonsAndExplicitValueRemainsAvailable() {
        var changed=CalculationProjection.change(sample(),Map.of("growth","0.10"));
        var projection=view(changed,link(true,"scenario"));
        var grid=projection.datasets().get("sensitivity");
        assertNull(grid.currentCell());
        assertFalse(JSON.valueToTree(grid).has("currentCell"));
        var row=grid.rows().get(1);
        assertFalse(row.cells().containsKey("growth1"));
        assertTrue(row.missing().get("growth1").contains("折现率"));
        assertTrue(row.cells().containsKey("growth0"));
        assertTrue(projection.summaryMarkdown().contains("折现率"));
        assertEquals("90.91",projection.datasets().get("metrics0").rows().getFirst().cells().get("value"));
    }

    @Test void currentCellUsesTheUnshiftedScenarioEvenForTiesAndReorderedGraphNodes() {
        var input=CalculationProjection.change(sample(),Map.of("wacc","0.12","growth","0.02"));
        var graph=Calculations.evaluate(input,VerifiedFacts.empty());
        var reordered=new CalcResult(graph.nodes().reversed(),graph.notes());
        var view=CalculationProjection.project(input,reordered,link(true,"scenario"),REF,AS_OF);
        var grid=view.datasets().get("sensitivity");
        var current=grid.currentCell();
        var row=grid.rows().stream().filter(r->r.id().equals(current.row())).findFirst().orElseThrow();
        assertEquals("1000.00",row.cells().get(current.column()));
        assertEquals("1000.00",grid.rows().getFirst().cells().get("growth0"));
        assertEquals("1000.00",grid.rows().getLast().cells().get("growth2"));
        var item=row.evidence().get(current.column());
        assertEquals("折现率 当前，增长率 当前",view.evidence().stream().filter(e->e.id().equals(item))
                .findFirst().orElseThrow().label());
        assertEquals(new Projection.CurrentCell("rate1","growth1"),current);
    }

    @Test void theLowerRateBoundaryDoesNotDropTheValidCurrentCellOrMarkAnInvalidNeighbor() {
        var input=CalculationProjection.change(sample(),Map.of("wacc","0.0001","growth","-0.9999"));
        var grid=view(input,link(true,"scenario")).datasets().get("sensitivity");
        assertEquals(new Projection.CurrentCell("rate1","growth1"),grid.currentCell());
        assertEquals("100.00",grid.rows().get(1).cells().get(grid.currentCell().column()));
        assertEquals(3,grid.rows().getFirst().missing().size());
        assertTrue(grid.rows().get(1).missing().containsKey("growth0"));
        var invalid=CalculationProjection.change(input,Map.of("growth","1"));
        var unavailable=view(invalid,link(true,"scenario")).datasets().get("sensitivity");
        assertNull(unavailable.currentCell());
        assertTrue(unavailable.rows().stream().allMatch(row->row.missing().size()==3));
    }

    @Test void rejectSubstitutionOfEvidenceUnknownRolesAndNonDecimalOrOffStepValues() {
        var input=sample();
        for (var bad:List.of("NaN","1e-3","0.01234","-0.01","1.01","0","10%"," 0.10","00.10"))
            assertThrows(IllegalArgumentException.class,()->CalculationProjection.change(input,Map.of("wacc",bad)));
        for (var key:List.of("costOfEquity","constructor","fcff1","stable","owner"))
            assertThrows(IllegalArgumentException.class,()->CalculationProjection.change(input,Map.of(key,"0.2")));
        var ref=new FactRef(UUID.randomUUID(),1,MARKER,"1");
        var operands=new ArrayList<>(input.operands());
        var original=operands.set(0,new Operand("wacc",ref,null,null));
        var sourced=new CalcInput("dcf","2",operands,List.of());
        var facts=new VerifiedFacts(Map.of(ref,new VerifiedFacts.Entry(original.literal().quantity(),Quality.available())),Map.of());
        var result=Calculations.evaluate(sourced,facts);
        var view=CalculationProjection.project(sourced,result,link(true,"base"),REF,AS_OF);
        assertFalse(JSON.writeValueAsString(view).contains(ref.documentId().toString()));
        assertFalse(JSON.writeValueAsString(view).contains(MARKER));
        assertTrue(view.controls().stream().noneMatch(c->c.id().equals("wacc")));
        assertThrows(IllegalArgumentException.class,()->CalculationProjection.change(sourced,Map.of("wacc","0.09")));
    }

    @Test void unauditedNotesAndInvalidRoleLabelsNeverReachTheProjection() {
        var bad=new CalcInput("dcf","2",List.of(literal(MARKER,"1","number")),List.of());
        var result=Calculations.evaluate(bad,VerifiedFacts.empty());
        result=new CalcResult(result.nodes(),List.of(MARKER,"<img src=x>"));
        var view=CalculationProjection.project(bad,result,link(true,"base"),REF,AS_OF);
        assertFalse(JSON.writeValueAsString(view).contains(MARKER));
        assertFalse(JSON.writeValueAsString(view).contains("<img"));
        assertTrue(view.controls().isEmpty());
        assertEquals(1,view.evidence().size());
        assertFalse(CalculationProjection.detail(result,view.evidence().getFirst().id()).orElseThrow().text().contains(MARKER));
    }
}
