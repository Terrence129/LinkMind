package com.linkmind.connector.finance;

import com.linkmind.Sha256;
import com.linkmind.finance.data.evidence.Quality;
import com.linkmind.finance.data.evidence.SourceResults;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MarketRowsTest {
    private final LocalDate day=LocalDate.of(2026,6,30);
    private final Instant now=Instant.parse("2026-08-10T02:00:00Z");
    private final Subject a=new Subject(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"CN",day);
    private final Subject b=new Subject(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"CN",day);

    private Query query(String currency,String session,String... fields) {
        return new Query(List.of(a,b),Arrays.stream(fields).map(name->new Query.Field(name,"1","money",currency,session)).toList(),
                new Query.PeriodRange(day.minusMonths(6),day),now,KnowledgeView.SYSTEM,Query.Freshness.LATEST,
                new Query.Adjustment(Query.Method.NONE,null));
    }

    @Test void offerProtocolIsNotAnIndependentSourceButRightsAndRefreshRemainDistinct() {
        var p=new SourceRights.Policy(Set.of("price"),Map.of(),"review","synthetic",0L,"quota",5,1,10,0,90);
        var connection=UUID.randomUUID();
        var rest=new RightsMapper.Grant("owner",UUID.randomUUID(),1,"fuyao","REST","CN","quote","local",
                "offer/rest",connection,1L,now.minusSeconds(1),now.plusSeconds(60),"{}");
        var mcp=new RightsMapper.Grant("owner",UUID.randomUUID(),1,"fuyao","MCP","CN","quote","local",
                "offer/mcp",connection,1L,now.minusSeconds(1),now.plusSeconds(60),"{}");
        var q=query("CNY","regular","price");
        var budget=new Access.Budget(now.plusSeconds(10),1,1000,1,0,0);
        var first=new Access("owner",rest.id(),1,"fuyao",Access.Protocol.REST,Access.Purpose.DISPLAY,Access.OWNER_WEB,
                "CN","quote","local",UUID.randomUUID(),rest.expiresAt(),budget);
        var second=new Access("owner",mcp.id(),1,"fuyao",Access.Protocol.MCP,Access.Purpose.DISPLAY,Access.OWNER_WEB,
                "CN","quote","local",UUID.randomUUID(),mcp.expiresAt(),budget);
        var key=SourceReader.semanticKey(q,first,rest,p);
        assertEquals(key,SourceReader.semanticKey(q,second,mcp,p));
        var refresh=new Query(q.subjects(),q.fields(),q.period(),q.asOf(),q.view(),Query.Freshness.REFRESH,q.adjustment());
        assertNotEquals(SourceReader.semanticKey(refresh,first,rest,p),SourceReader.semanticKey(refresh,second,mcp,p));
        assertNotEquals(key,SourceReader.semanticKey(query("CNY","post","price"),second,mcp,p));
        var changed=new SourceRights.Policy(Set.of("price"),Map.of(),"other","synthetic",0L,"quota",5,1,10,0,90);
        assertNotEquals(key,SourceReader.semanticKey(q,second,mcp,changed));
        var exact=com.linkmind.connector.protocol.ConnectorTransport.parseArguments("{\"price\":12.1234567890123456789}");
        assertEquals("12.1234567890123456789",MarketRows.decimal(exact.path("price")));
    }

    @Test void fuyaoSnapshotCannotUseGroupTimestampOrPositionToInventATick() {
        var data=SourceReader.JSON.readTree("""
                {"timestamp":1786327200000,"item":[{"thscode":"000010.SZ","last_price":12.50,
                       "price_change_ratio_pct":1.74,"prev_price":12.40}]}
                """);
        var symbols=List.of(new MarketRows.Symbol(b,"000011.SZ","CNY"),new MarketRows.Symbol(a,"000010.SZ","CNY"));
        var q=query("CNY","regular","price","previousClose","changeRate");
        var rows=MarketRows.decode("quote",symbols,q,data,now,0,false,false);
        assertEquals(Quality.Presence.MISSING,rows.getFirst().quality().presence());
        assertEquals("0.0174",rows.getLast().fields().get("changeRate"));
        assertNull(rows.getLast().fields().get("observedAt"));
        assertFalse(rows.getLast().quality().verified());
        assertEquals("unknown",rows.getLast().fields().get("delayStatus"));
        var duplicate=SourceReader.JSON.readTree("""
                {"item":[{"thscode":"000010.SZ"},{"thscode":"000010.SZ"}]}
                """);
        assertEquals("duplicate_group",MarketRows.decode("quote",symbols,q,duplicate,now,0,false,false)
                .getLast().quality().reason());
        assertEquals("none",Fuyao.args(q,"daily",List.of("000010.SZ")).get("adjust"));
        assertThrows(IllegalArgumentException.class,()->Fuyao.args(q,"daily",Collections.nCopies(11,"000010.SZ")));
        assertThrows(IllegalArgumentException.class,()->Fuyao.args(q,"quote",List.of("000010.SZ&limit=10000")));
    }

    @Test void noDebtAttributionOrFiscalBasisSubstitution() {
        var data=SourceReader.JSON.readTree("""
                {"item":[{"thscode":"000010.SZ","item":[{"thscode":"000010.SZ","period":"quarterly",
                  "currency":"CNY","period_end_ms":%d,"report_date_ms":%d,"operating_income":0,"net_profit":-20,
                  "parent_holder_net_profit":-13,"act_cash_flow_net":80,"total_debt":201}]}]}
                """.formatted(day.atStartOfDay(MarketRows.SH).toInstant().toEpochMilli(),
                        day.plusDays(20).atStartOfDay(MarketRows.SH).toInstant().toEpochMilli()));
        var symbols=List.of(new MarketRows.Symbol(a,"000010.SZ","CNY"));
        var income=MarketRows.decode("income",symbols,query("CNY","N/A","revenue","netIncome","parentNetIncome"),
                data,now,0,false,false).getFirst();
        assertEquals("0",income.fields().get("revenue"));
        assertEquals("-20",income.fields().get("netIncome"));
        assertEquals("-13",income.fields().get("parentNetIncome"));
        assertEquals("unknown",income.fields().get("basis"));
        assertEquals(day.plusDays(20),income.time().publishedOn());
        assertEquals("201",MarketRows.decode("balance",symbols,query("CNY","N/A","liabilities"),
                data,now,0,false,false).getFirst().fields().get("liabilities"));
        assertEquals("80",MarketRows.decode("cash",symbols,query("CNY","N/A","operatingCash"),
                data,now,0,false,false).getFirst().fields().get("operatingCash"));
        assertFalse(MarketRows.FIELDS.get("balance").containsKey("debt"));
        assertFalse(MarketRows.FIELDS.get("cash").containsKey("maintenanceCapex"));
    }

    @Test void longbridgeTicksAreSessionSpecificAndBmpDelayAppliesToEntireBatch() {
        var stamp=now.getEpochSecond();
        var data=SourceReader.JSON.readTree("""
                {"secu_quote":[{"symbol":"X.US","last_done":"12.34","timestamp":"%d","trade_status":0,
                    "pre_market_quote":{"last_done":"11.01","timestamp":"%d"}}]}
                """.formatted(stamp,stamp-300));
        var us=List.of(new MarketRows.Symbol(a,"X.US","USD"));
        var pre=MarketRows.decode("quote",us,query("USD","pre","price"),data,now,0,true,false).getFirst();
        assertEquals("11.01",pre.fields().get("price"));
        assertEquals(now.minusSeconds(300).toString(),pre.fields().get("observedAt"));
        assertEquals("America/New_York",pre.fields().get("zone"));
        assertTrue(pre.quality().flags().contains(Quality.Flag.STALE));
        var display=SourceResults.observed("X",pre,List.of(new Query.Field("price","1","price","USD","pre"))).getFirst();
        assertEquals("price",display.metric());
        assertEquals("最新成交价",display.caption());
        assertEquals("USD",display.unit());
        assertTrue(display.period().contains("盘前") && display.period().contains("-04:00"));
        assertTrue(display.quality().contains("非实时"));
        var hongKong=new ArrayList<MarketRows.Symbol>();
        var hk=SourceReader.JSON.createObjectNode();
        var groups=hk.putArray("secu_quote");
        for (int i=1;i<=21;i++) {
            hongKong.add(new MarketRows.Symbol(a,i+".HK","HKD"));
            groups.addObject().put("symbol",i+".HK").put("timestamp",Long.toString(stamp)).put("trade_status",0).put("last_done","9.99");
        }
        var rows=MarketRows.decode("quote",hongKong,query("HKD","regular","price"),hk,now,0,true,true);
        assertTrue(rows.stream().allMatch(r->r.fields().get("delayStatus").equals("delayed")));
        assertThrows(IllegalArgumentException.class,()->Longbridge.body(List.of("X.US","https://x.example")));
        var key=new Longbridge.QuoteKey("synthetic","sample_secret","sample_token");
        var request=Longbridge.body(List.of("X.US"));
        assertEquals("{\"symbol\":[\"X.US\"]}",request);
        var signed=Longbridge.sign(key,request,stamp);
        assertFalse(signed.toString().contains("sample_secret"));
        assertEquals("sample_token",signed.get("Authorization"));
        assertNotEquals(signed.get("X-Api-Signature"),Longbridge.sign(key,request,stamp+1).get("X-Api-Signature"));
    }

    @Test void hkmaRateIsHkdPerYuanAndNotIntraday() {
        var data=SourceReader.JSON.readTree("""
                {"header":{"error_code":"0"},"result":{"records":[{"end_of_day":"2026-06-30","cny":1.25}]}}
                """);
        var item=MarketRows.hkma(a,day,data,now);
        assertEquals(0,new BigDecimal("800").compareTo(MarketRows.convertHkdToCny(new BigDecimal("1000"),item)));
        assertEquals("daily",item.fields().get("delayStatus"));
        assertEquals(Quality.Presence.MISSING,MarketRows.hkma(a,day.minusDays(1),data,now).quality().presence());
        assertThrows(IllegalArgumentException.class,()->MarketRows.convertHkdToCny(BigDecimal.ONE,
                MarketRows.hkma(a,day.plusDays(1),data,now)));
    }

    @Test void opaqueCursorAndResponseStatusHaveSeparateChecks() {
        var pages=new ArrayList<String>();
        var first=SourceReader.JSON.readTree("{\"items\":[{\"seq\":\"101\"}],\"next_ctime\":\"1.10020E9\"}");
        assertEquals(List.of("101"),Fuyao.noticeIds(c->{
            pages.add(c);
            return c.equals("0")?first:SourceReader.JSON.readTree("{\"items\":[]}");
        }));
        assertEquals(List.of("0","1.10020E9"),pages);
        assertThrows(IllegalArgumentException.class,()->Fuyao.noticeIds(c->first));
        assertEquals("daily_limited",SourceDispatch.classify(429,"{\"code\":4001,\"message\":\"daily_limited\"}"));
        assertEquals("rate_limited",SourceDispatch.classify(200,"{\"code\":4001,\"message\":\"rate_limited\"}"));
        assertEquals("business_failure",SourceDispatch.classify(200,"{\"code\":42,\"data\":{}}"));
        assertEquals("permission_denied",SourceDispatch.classify(403,""));
        assertEquals("redirect_rejected",SourceDispatch.classify(302,""));
        assertThrows(IllegalArgumentException.class,()->SourceReader.requireData(SourceReader.JSON.readTree("{\"code\":0}")));
    }

    @Test void edgarAccessionsShardsAndLateAcceptance() {
        String old="""
                {"accessionNumber":["0001234567-25-000001"],"form":["10-K/A"],"filingDate":["2025-06-02"],
                 "primaryDocument":["issuer.htm"],"reportDate":["2024-12-28"],"acceptanceDateTime":["2025-05-30T22:00:00Z"]}
                """;
        String recent=old.replace("25-000001","26-000001").replace("2025-06-02","2026-06-02");
        String root="""
                {"cik":"1234567","filings":{"recent":%s,"files":[{"name":"CIK0001234567-submissions-001.json",
                    "filingFrom":"2024-01-01","filingTo":"2025-12-31"}]}}
                """.formatted(recent);
        var paths=new ArrayList<String>();
        var filings=SecFilings.catalog("1234567",LocalDate.parse("2025-01-01"),day,url->{
            paths.add(url);
            return paths.size()==1?root:old;
        });
        assertEquals(2,paths.size());
        assertEquals("https://data.sec.gov/submissions/CIK0001234567.json",paths.getFirst());
        assertEquals("https://www.sec.gov/Archives/edgar/data/1234567/000123456725000001/issuer.htm",filings.getLast().url());
        assertFalse(filings.getLast().information(now).visible(Instant.parse("2025-05-30T23:00:00Z"),KnowledgeView.PUBLIC));
        assertTrue(filings.getLast().information(now).visible(Instant.parse("2025-06-03T04:00:00Z"),KnowledgeView.PUBLIC));
        assertThrows(IllegalArgumentException.class,()->SecFilings.padded("../1"));
        assertFalse(SecFilings.safe("../orders.htm"));
        assertThrows(IllegalArgumentException.class,()->new SecFilings(null,"",null));
        assertThrows(IllegalArgumentException.class,()->SecFilings.catalog("1234567",day.minusYears(2),day,
                url->root.replace("CIK0001234567-submissions-001.json","https://example.invalid/a")));
    }
}
