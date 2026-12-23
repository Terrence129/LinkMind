package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class LegacyProjectionTest {
    private static final JsonMapper JSON=JsonMapper.builder().build();

    private static Projection view(JsonNode source) {
        var time=Instant.parse("2026-01-01T00:00:00Z");
        var link=new ResultLink(UUID.randomUUID(),"a".repeat(64),UUID.randomUUID(),UUID.randomUUID(),1,1,1,
                "base",true,1,"epoch",time.plusSeconds(600).atOffset(ZoneOffset.UTC),time.plusSeconds(15).atOffset(ZoneOffset.UTC));
        return LegacyProjection.project(source,link,UUID.randomUUID(),time);
    }

    private static ObjectNode annual() {
        var receipt=JSON.createObjectNode().put("unit","CNY").put("basis","annual");
        var periods=receipt.putObject("statements");
        for (var values:new int[][]{{2025,50,58,-8},{2024,55,-5,60},{2023,60},{2022,50,30,20},{2021,40,44,-4}}) {
            var period=periods.putObject(values[0]+"-12-31");
            var inputs=period.putObject("inputs");
            inputs.putObject("netIncome").put("value",values[1]).put("unverified",true);
            if (values.length==2) continue;
            inputs.putObject("operatingCash").put("value",values[2]).put("reference","PRIVATE");
            period.put("netIncomeMinusOperatingCash",values[3]);
        }
        return receipt;
    }

    @Test void annualComparisonKeepsBothInputsGapsAndTheOriginalTable() {
        var receipt=annual();
        var before=view(receipt);
        assertTrue(before.summaryMarkdown().contains("2024 年净利润减经营现金流为 60 CNY"));
        var chart=before.plan().at("/nodes/0");
        assertEquals("bar",chart.path("mark").asString());
        assertEquals("end",chart.path("x").asString());
        assertEquals("gap",chart.path("y").asString());
        assertEquals(before.plan(),ResultPlan.validate(before.plan().toString(),before));
        var data=before.datasets().get(chart.path("dataset").asString());
        assertEquals("date",data.columns().getFirst().kind());
        assertEquals("CNY",data.columns().getLast().unit());
        assertEquals(List.of("-4","20","missing","60","-8"),
                data.rows().stream().map(r->r.cells().getOrDefault("gap","missing")).toList());
        var gap=data.rows().get(2);
        assertEquals("2023-12-31",gap.cells().get("end"));
        assertEquals("60",gap.cells().get("netIncome"));
        assertNotNull(gap.missing().get("operatingCash"));
        assertNotNull(gap.missing().get("gap"));
        assertEquals("-5",data.rows().get(3).cells().get("operatingCash"));
        assertTrue(before.datasets().containsKey("statements"));
        assertEquals(List.of("未核实的输入","当轮连接器回执"),before.sourceLabels());
        assertFalse(JSON.writeValueAsString(before).contains("PRIVATE"));

        ((ObjectNode)receipt.at("/statements/2024-12-31/inputs/operatingCash")).put("value",-8);
        ((ObjectNode)receipt.at("/statements/2024-12-31")).put("netIncomeMinusOperatingCash",63);
        assertEquals("63",view(receipt).datasets().get("gaps").rows().get(3).cells().get("gap"));
        assertEquals("60",data.rows().get(3).cells().get("gap"));
    }

    @Test void preserveTheTextTableWhenAnAnnualChartWouldMislead() {
        assertNull(view(annual().put("basis","ytd")).plan());
        assertNull(view(annual().put("unit","CNY PRIVATE")).plan());
        var receipt=annual();
        var periods=(ObjectNode)receipt.get("statements");
        periods.remove("2024-12-31");
        periods.remove("2025-12-31");
        var year=(ObjectNode)periods.get("2022-12-31");
        year.remove("netIncomeMinusOperatingCash");
        assertNull(view(receipt).plan());
        var limit=new BigDecimal("20.000000000000000001");
        year.put("netIncomeMinusOperatingCash",limit);
        assertEquals(limit.toPlainString(),view(receipt).datasets().get("gaps").rows().get(1).cells().get("gap"));
        var precise=new BigDecimal("20.0000000000000000001");
        year.put("netIncomeMinusOperatingCash",precise);
        var fallback=view(receipt);
        assertNull(fallback.plan());
        assertFalse(fallback.datasets().containsKey("gaps"));
        assertTrue(fallback.datasets().get("statements").rows().stream()
                .anyMatch(r->precise.toPlainString().equals(r.cells().get("value"))));
    }

    @Test void onlyKnownPeriodsAndNumericFieldsCanReachTheReadOnlyView() {
        var source=JSON.readTree("""
            {"entity":"PRIVATE","scope":"PRIVATE","unit":"CNY PRIVATE","basis":"ytd","limits":"PRIVATE",
             "sources":{"PRIVATE":{"source":"PRIVATE","tool":"PRIVATE"}},"statements":{
               "PRIVATE":{"netMarginPct":9000},
               "2025-06-30":{"inputs":{"netIncome":{"value":110,"reference":"PRIVATE"},"PRIVATE":{"value":7777}},
                 "netMarginPct":12.34567891,"operatingCashToNetIncome":0.5,"balanceResidual":-2,"cashResidual":3,
                 "singleQuarter":{"netIncome":15,"operatingCash":4,"assets":8888},
                 "yearOverYear":{"netIncome":{"change":30,"growthPct":37.5},"revenue":{"change":5,"growthUnavailable":"PRIVATE"}}},
               "2025-09-30":{"conversionUnavailable":"PRIVATE","cashResidual":"PRIVATE"}}}
            """);
        var result=view(source);
        var payload=JSON.writeValueAsString(result);
        assertFalse(payload.contains("PRIVATE"));
        for (var invalid:new String[]{"7777","8888","9000"}) assertTrue(result.datasets().get("statements").rows()
                .stream().noneMatch(r->invalid.equals(r.cells().get("value"))));
        assertTrue(payload.contains("单季净利润"));
        assertTrue(payload.contains("12.34567891"));
        assertTrue(payload.contains("基期非正"));
        assertTrue(payload.contains("净利润非正"));
        assertTrue(payload.contains("资产负债勾稽差额"));
        assertTrue(payload.contains("原输入单位待核"));
        assertTrue(result.controls().isEmpty());
        assertNull(result.plan());
    }

    @Test void allNineValuationCellsKeepV1AmountsWithoutRecomputingOrEchoingAssumptions() {
        var source=JSON.createObjectNode().put("unit","CNY millions").put("valuationMethod","PRIVATE");
        var rows=source.putArray("enterpriseValues");
        for (var r:new String[]{"0.10","0.09","0.11"}) for (var g:new String[]{"0","-0.01","0.01"})
            rows.addObject().put("wacc",new BigDecimal(r)).put("growth",new BigDecimal(g))
                    .put("pvExplicit",new BigDecimal("173.553719")).put("pvTerminal",new BigDecimal("826.446281"))
                    .put("value",1000).put("source","PRIVATE");
        var dcf=view(source).datasets().get("sensitivity");
        assertNull(dcf.currentCell());
        source.putObject("forecastAssumptions").put("wacc",new BigDecimal("0.1100")).put("growth",new BigDecimal("-0.01"));
        assertEquals(new Projection.CurrentCell("case7","value"),view(source).datasets().get("sensitivity").currentCell());
        rows.set(0,rows.get(7));
        assertNull(view(source).datasets().get("sensitivity").currentCell());
        assertEquals(9,dcf.rows().size());
        assertEquals("1000.000000",dcf.rows().getFirst().cells().get("value"));
        assertEquals("173.553719",dcf.rows().getFirst().cells().get("pvExplicit"));
        assertEquals("百万 CNY",dcf.columns().getLast().unit());
        assertFalse(JSON.writeValueAsString(dcf).contains("PRIVATE"));
    }

    @Test void rejectAnUnusableOrUntrustedReceipt() {
        assertThrows(IllegalArgumentException.class,()->view(JSON.readTree("""
                {"statements":{"2026-03-31":{"netMarginPct":"<script>"}}}
                """)));
    }
}
