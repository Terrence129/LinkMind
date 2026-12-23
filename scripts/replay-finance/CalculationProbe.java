package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.Fact;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static com.linkmind.finance.input.ContractProbe.*;
import static org.junit.jupiter.api.Assertions.*;

public final class CalculationProbe {
    private static Operand literal(String role,String value,String unit,String metric,String basis,int year) {
        LocalDate end=LocalDate.of(year,12,31);
        var q=new Operand.Quantity(value,unit,Set.of("money","price").contains(unit)?"CNY":null,1,
                new Operand.Period(basis.equals("instant")?end:end.withDayOfYear(1),end,year,4,basis),
                metric,"Q","consolidated","a");
        return new Operand(role,null,null,new Operand.Literal(q,Operand.Author.assistant,"anonymous scenario"));
    }

    private static Map<String,CalcResult.Node> evaluate(String method,List<Operand> inputs,VerifiedFacts facts) {
        var result=Calculations.evaluate(new CalcInput(method,"2",inputs,List.of()),facts);
        var nodes=new HashMap<String,CalcResult.Node>();
        for (var node:result.nodes()) {
            assertEquals("2",node.version());
            assertTrue(nodes.keySet().containsAll(node.inputs()));
            assertNull(nodes.put(node.nodeId(),node));
            assertNotEquals(node.value()==null,node.reason()==null);
        }
        return nodes;
    }

    private static BigDecimal amount(Map<String,CalcResult.Node> nodes,String key) {
        var node=nodes.get(key);
        assertNotNull(node,key);
        assertNotNull(node.value(),key);
        return new BigDecimal(node.value());
    }

    private static Map<String,CalcResult.Node> flow(String method,String... pairs) {
        var inputs=new ArrayList<Operand>();
        for (int i=0;i<pairs.length;i+=2) inputs.add(literal(pairs[i],pairs[i+1],"money",pairs[i],"annual",2026));
        return evaluate(method,inputs,VerifiedFacts.empty());
    }

    private static Fact fact(JsonNode data,int i) {
        var source=data.at("/filings/rows/"+i);
        var node=(ObjectNode)data.get("fact").deepCopy();
        var ref=(ObjectNode)node.get("ref");
        ref.put("documentId",new UUID(0,i==0?1:2).toString()).put("rev",source.get("rev").asInt())
                .put("factKey",source.get("location").asString());
        ((ObjectNode)node.get("evidence")).put("locator",source.get("location").asString())
                .put("externalDocId",source.get("doc").asString());
        ((ObjectNode)node.get("period")).put("end",source.get("end").asString());
        node.set("comparabilityId",source.get("comparable"));
        node.put("raw",source.get("cfo").asString()).put("value",source.get("cfo").asString()+"0000");
        return JSON.treeToValue(node,Fact.class);
    }

    private static void derive(JsonNode data,int index,String expected) {
        var previous=fact(data,0);
        var current=fact(data,index);
        var operands=List.of(new Operand("previous",previous.ref(),null,null),new Operand("current",current.ref(),null,null));
        var result=evaluate("quarter",operands,VerifiedFacts.of(List.of(previous,current)));
        if (expected==null) {
            assertTrue(result.values().stream().anyMatch(node->node.reason()!=null));
            assertFalse(result.containsKey("singleQuarter") && result.get("singleQuarter").value()!=null);
        } else {
            same(expected,amount(result,"singleQuarter"));
            assertEquals(2,result.get("singleQuarter").inputs().size());
        }
        assertThrows(IllegalArgumentException.class,()->evaluate("quarter",operands,VerifiedFacts.of(List.of(current))));
    }

    private static Operand asOf(String role,String value,String unit) {
        return literal(role,value,unit,role,"instant",2025);
    }

    private static void bank() {
        var inputs=new ArrayList<>(List.of(asOf("openingBook","100","money"),asOf("costOfEquity","0.1","ratio"),
                literal("minimumBook1","110","money","minimumBook","instant",2026)));
        for (var e:Map.of("netIncome","12","dividend","4","cleanSurplusAdjustment","0","newCapital","0","buybacks","0").entrySet())
            inputs.add(literal(e.getKey()+"1",e.getValue(),"money",e.getKey(),"forecast",2026));
        var result=evaluate("bankEquity",inputs,VerifiedFacts.empty());
        same("108",amount(result,"closingBook1"));
        same("2",amount(result,"residualIncome1"));
        same("2",amount(result,"maxDividend1"));
        same("-2",amount(result,"capitalHeadroom1"));
    }

    private static void diluted() {
        var inputs=new ArrayList<Operand>();
        for (var e:Map.of("issuedShares","110","treasuryShares","10","vestedDilution","0",
                "equivalentClassShares","0","conversionShares","25").entrySet())
            inputs.add(asOf(e.getKey(),e.getValue(),"shares"));
        inputs.add(asOf("convertibleInDebt","0","money"));
        inputs.add(asOf("conversionCashAdjusted","1","number"));
        var result=evaluate("shareCount",inputs,VerifiedFacts.empty());
        same("100",amount(result,"outstandingShares"));
        same("125",amount(result,"dilutedShares"));
        inputs.set(5,asOf("convertibleInDebt","120","money"));
        var wrong=evaluate("shareCount",inputs,VerifiedFacts.empty());
        assertFalse(wrong.containsKey("dilutedShares") && wrong.get("dilutedShares").value()!=null);
    }

    private static void dcf(JsonNode vector) {
        var inputs=new ArrayList<>(List.of(asOf("wacc",vector.at("/dcf/wacc").asString(),"ratio"),
                asOf("growth",vector.at("/dcf/growth").asString(),"ratio"),asOf("stable","1","number")));
        int i=0;
        for (var flow:vector.get("flows")) {
            i++;
            inputs.add(literal("fcff"+i,flow.asString(),"money","fcff","forecast",2025+i));
        }
        var result=evaluate("dcf",inputs,VerifiedFacts.empty());
        for (var name:List.of("pvExplicit","pvTerminal","enterpriseValue")) {
            var expected=new BigDecimal(vector.at("/exact/"+name).asString());
            assertTrue(expected.subtract(amount(result,name)).abs().compareTo(new BigDecimal("1E-25"))<0);
        }
        assertFalse(result.containsKey("perShare") && result.get("perShare").value()!=null);
    }

    public static void run(JsonNode data) {
        checkCase("F1 F7 original",()->derive(data,1,"40000"));
        checkCase("F7 corrected",()->derive(data,2,"30000"));
        checkCase("F7 incompatible",()->derive(data,3,null));
        checkCase("F3 issuer",()->{
            var result=flow("issuerFcf","operatingCash","26","capex","651","content","46","lease","20","issuerAdjustedFcf","169");
            same("-691",amount(result,"reportedFcf"));
            same("860",amount(result,"impliedAdjustment"));
        });
        checkCase("F4 FCFE with WACC",()->{
            var result=evaluate("dcf",List.of(asOf("wacc","0.10","ratio"),asOf("growth","0.02","ratio"),
                    asOf("stable","1","number"),literal("fcfe1","80","money","fcfe","forecast",2026)),VerifiedFacts.empty());
            assertTrue(result.values().stream().anyMatch(node->node.reason()!=null));
            assertFalse(result.containsKey("equityValue") || result.containsKey("enterpriseValue"));
        });
        checkCase("F8 prepaid",()->same("100",amount(flow("prepayment","prepaid","60","settlement","40",
                "reclassified","60"),"cashPaid")));
        checkCase("F8 owner profit",()->same("80",amount(flow("ownerEarnings","normalizedIncome","100","nonCash","20",
                "maintenance","30","workingCapitalChange","10"),"ownerEarnings")));
        checkCase("F8 owner CFO",()->same("80",amount(flow("ownerEarnings","operatingCash","110","maintenance","30"),"ownerEarnings")));
        checkCase("F9 dilution",CalculationProbe::diluted);
        checkCase("F9 capital",CalculationProbe::bank);
        int index=0;
        for (var vector:data.get("dcf")) checkCase("F4 F5 DCF "+(++index),()->dcf(vector));
    }
}
