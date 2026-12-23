package com.linkmind.finance.calculation;

import com.linkmind.finance.calculation.Operand.*;
import com.linkmind.finance.data.evidence.Quality;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CalculationsTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Period year=period("2025-01-01","2025-12-31",2025,4,"annual");
    private final Period q1=period("2026-01-01","2026-03-31",2026,1,"ytd");
    private final Period h1=period("2026-01-01","2026-06-30",2026,2,"ytd");

    private Period period(String from,String end,int fy,int quarter,String basis) {
        return new Period(LocalDate.parse(from),LocalDate.parse(end),fy,quarter,basis);
    }

    private Operand literal(String role,String value,String metric,Period period,String comparison) {
        var quantity=new Quantity(value,"money","CNY",1,period,metric,"X","consolidated",comparison);
        return new Operand(role,null,null,new Literal(quantity,Author.assistant,"synthetic assumption"));
    }

    private Operand item(String role,String value) { return literal(role,value,role,year,"original"); }

    private Map<String,CalcResult.Node> calc(String method,Operand... operands) {
        var input=new CalcInput(method,"2",List.of(operands),List.of());
        var nodes=new LinkedHashMap<String,CalcResult.Node>();
        for (var node:Calculations.evaluate(input,VerifiedFacts.empty()).nodes()) {
            assertTrue(nodes.keySet().containsAll(node.inputs()),node.nodeId());
            assertNull(nodes.put(node.nodeId(),node));
        }
        return nodes;
    }

    @Test void normalizedFactAndAssumptionKeepTheirSeparateOrigins() throws Exception {
        var folder="/finance/calculation/";
        var request=json.readValue(getClass().getResourceAsStream(folder+"quarter.json"),CalcInput.class);
        assertThrows(RuntimeException.class,()->json.readValue(getClass().getResourceAsStream(
                folder+"invalid-operand.json"),Operand.class));
        var ref=request.operands().getFirst().factRef();
        var amount=new Quantity("120000","money","CNY",1,h1,"operatingCash",
                request.operands().getLast().literal().quantity().subject(),"consolidated","initial");
        var facts=new VerifiedFacts(Map.of(ref,new VerifiedFacts.Entry(amount,Quality.available())),Map.of());
        var graph=Calculations.evaluate(request,facts);
        var result=graph.nodes().getLast();
        assertEquals("40000",result.value());
        assertEquals(LocalDate.parse("2026-04-01"),result.period().start());
        assertTrue(result.quality().flags().contains(Quality.Flag.UNVERIFIED));
        assertEquals(ref,graph.nodes().getFirst().source().factRef());
        assertThrows(IllegalArgumentException.class,()->Calculations.evaluate(request,VerifiedFacts.empty()));
        var conflict=new VerifiedFacts.Entry(amount,Quality.available().with(Quality.Flag.CONFLICT,"conflict"));
        var blocked=Calculations.evaluate(request,new VerifiedFacts(Map.of(ref,conflict),Map.of()));
        assertNull(blocked.nodes().getLast().value());
    }

    @Test void adjacentFlowsRejectStocksGapsAndMixedRestatements() {
        var half=literal("current","12","operatingCash",h1,"v1");
        var first=literal("previous","8","operatingCash",q1,"v1");
        assertEquals("4",calc("quarter",first,half).get("singleQuarter").value());
        assertEquals("8",calc("quarter",literal("current","8","operatingCash",q1,"v1")).get("singleQuarter").value());
        assertTrue(calc("quarter",half).containsKey("unavailable"));
        assertTrue(calc("quarter",half,literal("previous","8","operatingCash",q1,"v2")).containsKey("unavailable"));
        for(var metric:List.of("assets","shares","eps","margin"))
            assertTrue(calc("quarter",literal("current","8",metric,q1,"v1")).containsKey("unavailable"));
        var fy=period("2025-09-28","2026-09-26",2026,4,"annual");
        var nine=period("2025-09-28","2026-06-27",2026,3,"ytd");
        var annual=literal("current","100","revenue",fy,"v1");
        var prior=literal("previous","72","revenue",nine,"v1");
        var q4=calc("quarter",annual,prior).get("singleQuarter");
        assertEquals("28",q4.value());
        assertEquals(fy.end(),q4.period().end());
        assertTrue(calc("quarter",annual,first).containsKey("unavailable"));
    }

    @Test void trailingUsesContiguousFiscalQuartersOrSameBasisAnnualBridge() {
        var annual=literal("annual","100","revenue",year,"v1");
        var prev=literal("previous","35","revenue",period("2025-01-01","2025-06-30",2025,2,"ytd"),"v1");
        var current=literal("current","40","revenue",h1,"v1");
        assertEquals("105",calc("ttm",prev,current,annual).get("trailing").value());
        var quarters=new Operand[4];
        for (int i=0;i<4;i++) {
            var start=year.start().plusMonths(3*i);
            quarters[i]=literal("q"+(i+1),"25","revenue",new Period(start,start.plusMonths(3).minusDays(1),2025,i+1,"quarter"),"v1");
        }
        assertEquals("100",calc("ttm",quarters).get("trailing").value());
        quarters[2]=literal("q3","25","revenue",period("2025-07-02","2025-09-30",2025,3,"quarter"),"v1");
        assertTrue(calc("ttm",quarters).containsKey("unavailable"));
    }

    @Test void yoyUsesTheBaseWhileConversionUsesCurrentConsolidatedEarnings() {
        var current=literal("current","-5","netIncome",year,"v1");
        var prior=period("2024-01-01","2024-12-31",2024,4,"annual");
        assertEquals("-1.5",calc("yoy",current,literal("previous","10","netIncome",prior,"v1")).get("growth").value());
        assertNull(calc("yoy",current,literal("previous","0","netIncome",prior,"v1")).get("growth").value());
        var statements=calc("statements",item("netIncome","-5"),item("operatingCash","4"));
        assertEquals("-9",statements.get("incomeMinusCash").value());
        assertNull(statements.get("cashConversion").value());
        var fcf=calc("statements",item("operatingCash","1408636"),item("capex","17094700"));
        assertEquals("-15686064",fcf.get("simpleCashGap").value());
    }

    @Test void statementGapsAreLocalAndStockFlowTimingIsNotInterchangeable() {
        var instant=new Period(year.end(),year.end(),2025,4,"instant");
        var wrong=new Quantity("3","money","CNY",1,year,"netIncome","X","parent","original");
        var parent=new Operand("netIncome",null,null,new Literal(wrong,Author.assistant,"assumption"));
        var nodes=calc("statements",parent,item("operatingCash","9"),item("capex","6"),
                literal("assets","18","assets",instant,"original"),literal("liabilities","10","liabilities",instant,"original"),
                literal("equity","8","equity",instant,"original"));
        assertNull(nodes.get("cashConversion").value());
        assertEquals("3",nodes.get("simpleCashGap").value());
        assertEquals("0",nodes.get("balanceResidual").value());
        assertNull(calc("statements",item("assets","18"),item("liabilities","10"),item("equity","8"))
                .get("balanceResidual").value());
    }

    @Test void ownerEarningsPrepaymentsIssuerAndResearchBridgesStaySeparate() {
        assertEquals("80",calc("ownerEarnings",item("normalizedIncome","100"),item("nonCash","20"),
                item("maintenance","30"),item("workingCapitalChange","10")).get("ownerEarnings").value());
        assertEquals("80",calc("ownerEarnings",item("operatingCash","110"),item("maintenance","30")).get("ownerEarnings").value());
        assertTrue(calc("ownerEarnings",item("operatingCash","110"),item("maintenance","30"),
                item("workingCapitalChange","10")).containsKey("unavailable"));
        assertEquals("100",calc("prepayment",item("prepaid","60"),item("settlement","40"),
                item("reclassified","60")).get("cashPaid").value());
        var bridge=calc("issuerFcf",item("operatingCash","26"),item("capex","651"),item("content","46"),
                item("lease","20"),item("issuerAdjustedFcf","169"));
        assertEquals("-691",bridge.get("reportedFcf").value());
        assertEquals("860",bridge.get("impliedAdjustment").value());
        assertFalse(bridge.containsKey("fcff"));
    }

    @Test void noCombinedInterestAndDividendsOrDoubleCountedFinancing() {
        var cash=item("operatingCash","100");
        var capex=item("capex","20");
        var taxes=item("taxShield","3");
        var other=item("otherAdjustments","0");
        assertEquals("87",calc("cfoToFcff",cash,capex,taxes,other,item("operatingInterest","10")).get("fcff").value());
        assertEquals("77",calc("cfoToFcff",cash,capex,taxes,other,item("financingInterest","10")).get("fcff").value());
        assertTrue(calc("cfoToFcff",cash,capex,taxes,other,literal("operatingInterest","10",
                "pay_dividends_profits_interest_cash",year,"original")).containsKey("unavailable"));
        assertEquals("85",calc("fcfe",item("netIncome","100"),item("nonCash","10"),capex,
                item("workingCapitalChange","10"),item("netBorrowing","5")).get("fcfe").value());
        assertEquals("80",calc("fcff",item("nopat","100"),item("nonCash","10"),capex,
                item("workingCapitalChange","10")).get("fcff").value());
    }

    @Test void capitalFloorKeepsInputsButStopsUnstableRatio() {
        var begin=literal("openingCapital","90","openingCapital",period("2024-12-31","2024-12-31",2024,4,"instant"),"original");
        var end=literal("closingCapital","110","closingCapital",period("2025-12-31","2025-12-31",2025,4,"instant"),"original");
        assertEquals("0.15",calc("roic",item("nopat","15"),begin,end,item("capitalFloor","1")).get("return").value());
        var result=calc("roic",item("nopat","15"),begin,end,item("capitalFloor","100"));
        assertEquals("100",result.get("capitalBasis").value());
        assertNull(result.get("return").value());
    }
}
