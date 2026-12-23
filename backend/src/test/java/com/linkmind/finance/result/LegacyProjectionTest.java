package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ResultLink;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.math.BigDecimal;
import java.time.*;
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
