package com.linkmind.finance;

import com.linkmind.agent.tool.AgentTool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class FinancialAnalysisTest {
    private final ObjectMapper json=new ObjectMapper();
    private final FinancialAnalysis tool=new FinancialAnalysis(null,json);

    private Optional<JsonNode> evaluate(String args) {
        return tool.read(null,json.readTree("""
                {"entity":"样本","unit":"CNY millions","scope":"合并",
                """+args+"}"));
    }

    @Test void webOwnerOnlyAndNoPermanentCopy() {
        for (var entry:new String[]{"MAIN","CHAT","WORKER","EXTERNAL"}) {
            assertEquals(entry.equals("MAIN") || entry.equals("CHAT"),
                    tool.available(new AgentTool.Scope(null,entry,1,false,true,false)));
            assertFalse(tool.available(new AgentTool.Scope(null,entry,1,true,true,false)));
            assertFalse(tool.available(new AgentTool.Scope(null,entry,1,false,false,false)));
        }
        assertFalse(tool.retainReceipt());
    }

    @Test void cashConversionAndReconciliationKeepTheResidual() {
        var result=evaluate("""
                "periods":[
                  {"end":"2025-12-31","basis":"annual","revenue":1100,"netIncome":110,"operatingCash":55,
                   "assets":1000,"liabilities":600,"equity":399,"openingCash":32,"netCashChange":-9,"closingCash":22},
                  {"end":"2024-12-31","basis":"annual","revenue":1000,"netIncome":80,"operatingCash":96}]
                """).orElseThrow();
        var row=result.at("/statements/2025-12-31");
        assertTrue(row.at("/inputs/revenue/unverified").asBoolean());
        assertEquals(10,row.get("netMarginPct").asDouble());
        assertEquals(0.5,row.get("operatingCashToNetIncome").asDouble());
        assertEquals(55,row.get("netIncomeMinusOperatingCash").asInt());
        assertEquals(1,row.get("balanceResidual").asInt());
        assertEquals(-1,row.get("cashResidual").asInt());
        assertEquals(-41,row.at("/yearOverYear/operatingCash/change").asInt());
        assertEquals(37.5,row.at("/yearOverYear/netIncome/growthPct").asDouble());
        assertFalse(result.at("/statements/2024-12-31").has("balanceResidual"));
    }

    @Test void quarterlyFlowsExcludeBalanceStocksAndDoNotSkipGaps() {
        var rows=evaluate("""
                "periods":[
                  {"end":"2026-03-31","basis":"ytd","netIncome":-10,"operatingCash":22,"assets":45},
                  {"end":"2026-06-30","basis":"ytd","netIncome":0,"operatingCash":20,"assets":60},
                  {"end":"2026-12-31","basis":"ytd","netIncome":50},
                  {"end":"2027-03-31","basis":"ytd","netIncome":30}]
                """).orElseThrow().path("statements");
        assertEquals(-2,rows.at("/2026-06-30/singleQuarter/operatingCash").asInt());
        assertEquals(10,rows.at("/2026-06-30/singleQuarter/netIncome").asInt());
        assertFalse(rows.at("/2026-06-30/singleQuarter").has("assets"));
        assertFalse(rows.get("2026-12-31").has("singleQuarter"));
        assertEquals(30,rows.at("/2027-03-31/singleQuarter/netIncome").asInt());
        assertFalse(rows.at("/2027-03-31/yearOverYear/netIncome").has("growthPct"));
        assertFalse(rows.get("2026-06-30").has("operatingCashToNetIncome"));
    }

    @Test void fullYearAndNineMonthFlowsRecoverTheFourthQuarterRegardlessOfOrder() {
        String annual="""
                {"end":"2025-12-31","basis":"annual","revenue":100,"operatingCash":-10}
                """;
        String nine="""
                {"end":"2025-09-30","basis":"ytd","revenue":72,"operatingCash":3}
                """;
        for (String input:new String[]{annual+","+nine,nine+","+annual}) {
            var quarter=evaluate("\"periods\":["+input+"]").orElseThrow().at("/statements/2025-12-31/singleQuarter");
            assertEquals(28,quarter.get("revenue").asInt());
            assertEquals(-13,quarter.get("operatingCash").asInt());
        }
        assertTrue(evaluate("\"periods\":["+annual+","+nine.replace("ytd","annual")+"]").isEmpty());
        assertTrue(evaluate("\"periods\":["+annual+","+nine.replace("ytd","quarter")+"]").isEmpty());
    }

    @Test void forecastCashFlowsAreDiscountedAtEachPeriodEnd() {
        var values=evaluate("""
                "dcf":{"fcff":[100,100],"wacc":0.10,"growth":0}
                """).orElseThrow().get("enterpriseValues");
        assertEquals(9,values.size());
        assertEquals(1101.010101,values.get(2).get("value").asDouble(),1e-6);
        assertEquals(1000,values.get(0).get("value").asDouble(),1e-6);
        assertEquals(173.553719,values.get(0).get("pvExplicit").asDouble(),1e-6);
        assertEquals(1111.111111,values.get(3).get("value").asDouble(),1e-6);
        assertEquals(909.090909,values.get(6).get("value").asDouble(),1e-6);
    }

    @Test void rejectAmbiguousOrMathematicallyInvalidInputs() {
        String base="""
                {"end":"2025-12-31","basis":"annual","revenue":1}
                """;
        for (String second:new String[]{base,base.replace("annual","quarter"),base.replace("12-31","11-30"),
                base.replace("2025","bad"),base.replace("1}","null}"),base.replace("1}","\"1e999999999\"}")})
            assertTrue(evaluate("\"periods\":["+base+","+second+"]").isEmpty());
        for (var dcf:new String[]{"{\"fcff\":[100],\"wacc\":0.04,\"growth\":0.04}",
                "{\"fcff\":[-1],\"wacc\":0.1,\"growth\":0.02}","{}"})
            assertTrue(evaluate("\"dcf\":"+dcf).isEmpty());
    }
}
