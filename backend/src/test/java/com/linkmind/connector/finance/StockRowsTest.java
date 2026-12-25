package com.linkmind.connector.finance;

import com.linkmind.connector.FinancialEndpoints;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.*;

import static com.linkmind.connector.finance.SourceReader.JSON;
import static org.junit.jupiter.api.Assertions.*;

class StockRowsTest {
    private static final String CODE="000010.SZ";
    private final StockRows rows=new StockRows(new StockRows.Listing("合成甲",CODE));
    private static long day(String s) {
        return LocalDate.parse(s).atStartOfDay(MarketRows.SH).toInstant().toEpochMilli();
    }

    @Test void matchesExactActiveListingOnlyAndNeverUnlocksTheGenericEndpoint() {
        var data=JSON.readTree("""
                {"item":[{"asset_type":"a-share","currency":"CNY","name":"合成甲","ticker":"000010","exchange":"SZ","thscode":"000010.SZ"},
                {"asset_type":"a-share","currency":"CNY","name":"合成甲乙","ticker":"000011","exchange":"SZ","thscode":"000011.SZ"},
                {"asset_type":"a-share","currency":"CNY","name":"合成甲","ticker":"000012","exchange":"SZ","thscode":"000012.SZ","end_date":"2020-01-02"},
                {"asset_type":"fund-etf","currency":"CNY","name":"合成甲","ticker":"000013","exchange":"SZ","thscode":"000013.SZ"}]}
                """);
        var list=StockRows.listings(data);
        assertEquals(2,list.size());
        for (String key:List.of("合成甲","000010","000010.sz"))
            assertEquals(List.of(new StockRows.Listing("合成甲",CODE)),StockRows.exact(list,key));
        assertTrue(StockRows.exact(list,"合成").isEmpty());
        assertTrue(StockRows.validQuery("合成甲"));
        assertTrue(StockRows.validQuery("000010.sz"));
        assertFalse(StockRows.validQuery("12345678901"));
        assertFalse(StockRows.validQuery("600001.SH&limit=20"));
        assertFalse(StockRows.validName("甲\n乙"));
        assertTrue(FinancialEndpoints.restricted(Fuyao.HOST+"/mcp/meta"));
        assertTrue(FinancialEndpoints.restricted(Fuyao.HOST+"/mcp/a-share"));
    }

    @Test void usesSingleListingMcpContractAndPreservesBatchRestParameters() {
        var batch=Map.<String,Object>of("thscodes",CODE,"period","annual");
        assertEquals(Map.of("thscode",CODE,"period","annual"),Fuyao.mcpArgs(batch,"income"));
        assertEquals("get_a_share_financials_income_statements",Fuyao.tool("income"));
        assertEquals("get_a_share_prices_historical",Fuyao.tool("daily"));
        assertEquals("get_a_share_prices_snapshot",Fuyao.tool("quote"));
        assertEquals(CODE,batch.get("thscodes"));
        assertEquals("none",rows.params("daily","annual").get("adjust"));
        assertThrows(IllegalArgumentException.class,()->Fuyao.mcpArgs(Map.of("thscodes","000010.SZ,000011.SZ"),"cash"));
    }

    @Test void tiesPricesAndValuationsToRequestedCodeAndDistinguishesBatchTime() {
        var data=JSON.readTree("""
                {"timestamp":1700000000000,"item":[{"thscode":"000010.SZ","last_price":17.18,
                "price_change_ratio_pct":-1.25,"pe_ttm":21.19,"private":"ignored"}]}
                """);
        assertFalse(rows.add("quote","annual",data));
        assertTrue(rows.add("valuation","annual",data));
        var result=rows.result();
        assertEquals("-0.0125",result.at("/datasets/quote/rows/0/changeRate").asString());
        assertEquals("21.19",result.at("/datasets/valuation/multiples/pe_ttm").asString());
        assertTrue(result.at("/datasets/quote/batchTime").isString());
        assertFalse(result.toString().contains("observedAt"));
        assertFalse(result.toString().contains("ignored"));
        var other=JSON.readTree(data.toString().replace(CODE,"000011.SZ"));
        for (String dataset:List.of("quote","valuation"))
            assertThrows(IllegalArgumentException.class,()->rows.add(dataset,"annual",other));
    }

    @Test void computesOnMatchedAnnualPeriodsWithoutMixingParentAndConsolidatedProfit() {
        var income=JSON.readTree("""
                {"item":[{"thscode":"000010.SZ","period":"annual","period_end_ms":%d,"report_date_ms":%d,
                "currency":"CNY","operating_income":125,"net_profit":25,"parent_holder_net_profit":20},
                {"thscode":"000010.SZ","period":"annual","period_end_ms":%d,"report_date_ms":%d,
                "currency":"CNY","operating_income":100,"net_profit":20,"parent_holder_net_profit":10}]}
                """.formatted(day("2024-12-31"),day("2025-03-01"),day("2023-12-31"),day("2024-03-01")));
        assertTrue(rows.add("income","annual",income));
        var balance=JSON.readTree("""
                {"item":[{"thscode":"000010.SZ","period":"annual","period_end_ms":%d,"report_date_ms":%d,
                "currency":"CNY","assets_total":500,"total_debt":100,"holder_equity_total":400,"act_cash_flow_net":30}]}
                """.formatted(day("2024-12-31"),day("2025-03-01")));
        assertTrue(rows.add("balance","annual",balance));
        assertFalse(rows.add("cash","annual",balance));
        var summary=rows.result().at("/annualCalculations/2024-12-31");
        assertEquals(20,summary.path("netMarginPct").asInt());
        assertEquals(1.2,summary.path("operatingCashToNetIncome").asDouble());
        assertEquals(0,summary.path("balanceResidual").asInt(-1));
        assertEquals(100,summary.at("/yearOverYear/parentNetIncome/growthPct").asInt());
        assertEquals(25,summary.at("/yearOverYear/netIncome/growthPct").asInt());
        assertThrows(IllegalArgumentException.class,()->rows.add("income","quarterly",income));
        assertThrows(IllegalArgumentException.class,()->rows.add("income","annual",
                JSON.readTree(income.toString().replace(CODE,"000011.SZ"))));
    }
}
