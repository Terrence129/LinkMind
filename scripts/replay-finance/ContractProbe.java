package com.linkmind.finance.input;

import com.linkmind.conversation.result.ProtocolProbe;
import com.linkmind.conversation.work.WorkProbe;
import com.linkmind.finance.calculation.CalculationProbe;
import com.linkmind.finance.data.source.InformationTime;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.PortfolioPerformance;
import com.linkmind.finance.portfolio.PortfolioScenario;
import com.linkmind.finance.result.ProjectionProbe;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static com.linkmind.finance.portfolio.Portfolio.*;
import static com.linkmind.finance.portfolio.PortfolioPerformance.Flow;
import static com.linkmind.finance.portfolio.PortfolioScenario.*;
import static org.junit.jupiter.api.Assertions.*;

/** Package access on purpose: call the same parser as the private endpoint. This never starts the application. */
public final class ContractProbe {
    public static final ObjectMapper JSON=new ObjectMapper();
    private static int passed,failed;
    private static JsonNode data;
    private static final Instant NOW=Instant.parse("2026-06-10T02:06:00Z");
    private static final Shock UP=new Shock("XHKG",Factor.price,Change.relative,new BigDecimal("0.1"),"ratio");

    public static void checkCase(String name,Runnable test) {
        try {
            test.run();
            passed++;
        } catch (AssertionError | RuntimeException failure) {
            failed++;
            // Do not print arguments, comparison values, serialized bodies or caught exception messages.
            var at=Arrays.stream(failure.getStackTrace()).filter(s->s.getClassName().endsWith("Probe")).findFirst();
            System.err.println("FAILED "+name+" "+failure.getClass().getSimpleName()+" "+at.orElse(null));
        }
    }

    public static void same(String expected,BigDecimal actual) {
        assertNotNull(actual);
        assertEquals(0,new BigDecimal(expected).compareTo(actual));
    }

    public static void main(String[] args) throws Exception {
        data=JSON.readTree(System.in);
        checkCase("P0 quote and FX imports preserve custody",ContractProbe::replacement);
        checkCase("P1 P5 scaled",ContractProbe::scaled);
        checkCase("P1 H/V hidden projections",()->ProjectionProbe.run(data,visit(0),visit(2)));
        checkCase("P2 refresh policies",ContractProbe::policies);
        checkCase("P4 F10 missing",ContractProbe::missing);
        checkCase("F10 currencies, liabilities, short",ContractProbe::multi);
        checkCase("F10 split",ContractProbe::split);
        checkCase("F11 dated returns",ContractProbe::returns);
        int n=0;
        for (var input:data.get("invalid")) {
            checkCase("P0 reject "+(++n),()->assertEquals(422,
                    assertThrows(ResponseStatusException.class,()->parse(input)).getStatusCode().value()));
        }
        assertTrue(n>=16);
        for (var view:KnowledgeView.values())
            checkCase("D2 cutoffs "+view,()->time(view));
        checkCase("D10 date and private",ContractProbe::dates);
        ProtocolProbe.run(data);
        WorkProbe.run(data);
        CalculationProbe.run(data);
        System.err.printf("Component probes: %d passed, %d failed. No live service / UI claims.%n",passed,failed);
        if (failed!=0) System.exit(1);
    }

    private static PrivateImport.Parsed material(JsonNode node) {
        var upload=PrivateImport.request(new ByteArrayInputStream(JSON.writeValueAsBytes(node)),PrivateInput.Upload.class);
        return PrivateImport.positions(upload,upload.operationId(),NOW);
    }

    private static void replacement() {
        var quote=material(data.at("/replacement/0"));
        var fx=material(data.at("/replacement/1"));
        assertNull(quote.portfolio());
        assertNull(fx.portfolio());
        assertEquals(quote.market().asOf(),fx.market().asOf());
        assertTrue(quote.market().fx().isEmpty());
        assertTrue(fx.market().quotes().isEmpty());
        assertEquals(base(1).base(),new Market(quote.market().asOf(),quote.market().quotes(),fx.market().fx(),List.of()));
    }

    private static PortfolioScenario parse(JsonNode node) {
        var parsed=material(node);
        return new PortfolioScenario(parsed.portfolio(),parsed.market(),List.of());
    }

    private static PortfolioScenario base(int index) {
        return parse(data.get("portfolios").get(index));
    }

    private static List<PortfolioScenario> visit(int index) {
        var original=base(index);
        byte[] before=JSON.writeValueAsBytes(original.portfolio());
        var applied=original.apply(List.of(UP),false,true);
        var ended=applied.end();
        var refreshed=ended.refresh(original.portfolio(),base(index+1).base(),null,false).head();
        assertEquals(applied,applied.apply(List.of(UP),false,true));
        assertEquals(ended,ended.end());
        assertEquals(original,ended);
        assertNotEquals(original.base(),refreshed.base());
        assertArrayEquals(before,JSON.writeValueAsBytes(refreshed.portfolio()));
        return List.of(original,applied,ended,refreshed);
    }

    private static void scaled() {
        var a=visit(0);
        var b=visit(2);
        for (int i=0;i<4;i++) {
            var want=data.get("rounds").get(i);
            var ca=a.get(i);
            var cb=b.get(i);
            same(want.get("net").asString(),ca.value().net());
            same(ca.value().net().multiply(BigDecimal.valueOf(7)).toPlainString(),cb.value().net());
            var projection=ca.hidden(i==3?a.get(0).base():null);
            assertEquals(2,projection.weights().size());
            assertTrue(projection.weights().contains(new Weight("XHKG",want.get("hk").asString())));
            assertTrue(projection.weights().contains(new Weight("XSHG",want.get("local").asString())));
            if (i==1 || i==3) assertEquals(want.get("change").asString(),projection.change());
            assertEquals(projection,cb.hidden(i==3?b.get(0).base():null));
        }
    }

    private static void policies() {
        var a=base(0);
        var s=a.apply(List.of(UP),false,true);
        var b=base(1).base();
        var p=a.portfolio();
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,b,null,false));
        assertThrows(IllegalArgumentException.class,()->s.refresh(base(2).portfolio(),b,Policy.end,false));
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,b,Policy.end,true));
        assertEquals(s,s.refresh(p,b,Policy.keep,false).head());
        same("1928.20",s.refresh(p,b,Policy.keep,false).inspected().value().net());
        same("1928.20",s.refresh(p,b,Policy.end,false).head().value().net());
        same("2021.02",s.refresh(p,b,Policy.reapply,false).head().value().net());
        same("2089",s.apply(List.of(UP),true,true).value().net());
        var fx=new Shock("HKD",Factor.fx,Change.relative,new BigDecimal("0.1"),"ratio");
        var fxOnly=a.apply(List.of(fx),false,true);
        assertNotEquals(fxOnly.shocks(),s.shocks());
        same("1990",fxOnly.value().net());
        var delta=new Shock("HKD",Factor.cash,Change.absolute,BigDecimal.ONE,"HKD");
        assertThrows(IllegalArgumentException.class,()->s.apply(List.of(delta),false,true));
    }

    private static void missing() {
        var a=base(0);
        var b=base(1).base();
        for (var partial:List.of(new Market(b.asOf(),b.quotes(),List.of(),List.of()),
                new Market(b.asOf(),b.quotes().subList(0,1),b.fx(),List.of()))) {
            var value=new PortfolioScenario(a.portfolio(),partial,List.of()).value();
            assertEquals(1,value.covered());
            assertEquals(2,value.count());
            assertNull(value.net());
            assertThrows(IllegalArgumentException.class,()->a.refresh(a.portfolio(),partial,null,false));
        }
        for (int debt:List.of(1900,2000)) {
            var input=data.get("portfolios").get(0).deepCopy();
            ((tools.jackson.databind.node.ArrayNode)input.at("/data/positions")).addObject()
                    .put("positionId",new UUID(1,3).toString()).put("kind","liability").put("currency","CNY")
                    .put("cash",String.valueOf(debt));
            var hidden=parse(input).hidden(null);
            assertTrue(hidden.weights().isEmpty());
            assertNull(hidden.change());
        }
    }

    private static void multi() {
        var b=base(0).base();
        var tick=b.quotes().getFirst().tick();
        Instant anchor=b.asOf().minusSeconds(900);
        List<Position> lots=new ArrayList<>();
        List<Quote> prices=new ArrayList<>();
        for (var row:data.get("alternative").get("quotes")) {
            UUID id=new UUID(0,lots.size()+1);
            String unit=row.get(3).asString();
            lots.add(new Position(id,Kind.security,id,switch(unit) {
                case "USD" -> "XNAS"; case "CNY" -> "XSHG"; default -> "XHKG"; },
                    new BigDecimal(row.get(1).asString()),null,unit,anchor,null));
            prices.add(new Quote(id,unit,new BigDecimal(row.get(2).asString()),new BigDecimal(row.get(4).asString()),anchor,tick));
        }
        for (var key:List.of("cash","liabilities"))
            data.get("alternative").get(key).forEachEntry((currency,amount)->lots.add(new Position(
                    new UUID(0,lots.size()+1),key.equals("cash")?Kind.cash:Kind.liability,null,null,null,
                    new BigDecimal(amount.asString()),currency,null,null)));
        var rates=List.of(new Fx("HKD","CNY",new BigDecimal("0.875"),tick),new Fx("USD","CNY",new BigDecimal("7.25"),tick));
        var portfolio=new Portfolio(new UUID(1,1),anchor,"CNY",lots);
        var scenario=new PortfolioScenario(portfolio,new Market(b.asOf(),prices,rates,List.of()),List.of());
        same(data.get("otherNet").asString(),scenario.value().net());
    }

    private static void split() {
        var a=base(0);
        var b=base(1).base();
        var q=b.quotes().getFirst();
        Instant effect=b.asOf().minusSeconds(100);
        var after=new Quote(q.instrument(),"CNY",BigDecimal.valueOf(50),BigDecimal.ONE,effect,q.tick());
        var action=new Action(q.instrument(),effect,BigDecimal.TWO,BigDecimal.ZERO,"CNY",q.tick());
        var snap=new Market(b.asOf(),List.of(after,b.quotes().getLast()),b.fx(),List.of(action));
        same("1928.20",a.refresh(a.portfolio(),snap,null,false).head().value().net());
    }

    private static PortfolioPerformance.Entry entry(int day,Flow kind,int amount,Integer before) {
        return new PortfolioPerformance.Entry(Instant.EPOCH.plus(Duration.ofDays(day)),kind,
                BigDecimal.valueOf(amount),"CNY",null,before==null?null:BigDecimal.valueOf(before));
    }

    private static void returns() {
        var a=entry(0,Flow.opening,100,null);
        var b=entry(365,Flow.deposit,110,110);
        var c=entry(730,Flow.closing,198,null);
        for (var ledger:List.of(List.of(a,b,c),List.of(a,entry(47,Flow.dividend,7,null),entry(83,Flow.fee,2,null),b,c))) {
            var r=PortfolioPerformance.evaluate("CNY",ZoneOffset.UTC,ledger,true);
            same("-0.01",r.twr());
            assertNotNull(r.mwr());
            assertTrue(r.mwr().subtract(new BigDecimal(data.get("mwr").asString())).abs().compareTo(new BigDecimal("1E-8"))<0);
        }
        var partial=PortfolioPerformance.evaluate("CNY",ZoneOffset.UTC,List.of(a,b,c),false);
        assertNull(partial.mwr());
        assertNull(partial.twr());
        assertNull(PortfolioPerformance.evaluate("CNY",ZoneOffset.UTC,
                List.of(a,entry(365,Flow.deposit,110,null),c),true).twr());
    }

    private static Instant second(JsonNode value) {return Instant.ofEpochSecond(value.asLong());}

    private static void time(KnowledgeView view) {
        var expected=data.get("views").get(view.wire());
        var cutoffs=data.get("cutoffs");
        for (int i=0;i<cutoffs.size();i++) {
            Integer actual=null;
            for (var v:data.get("versions")) {
                var t=new InformationTime(second(v.get("publishedAt")),null,"UTC",second(v.get("sourceAvailableAt")),
                        second(v.get("receivedAt")),second(v.get("validatedAt")),false,null);
                if (t.visible(second(cutoffs.get(i)),view)) actual=Integer.valueOf(v.get("value").asString());
            }
            assertEquals(expected.get(i).isNull()?null:Integer.valueOf(expected.get(i).asInt()),actual);
        }
    }

    private static void dates() {
        var dateOnly=new InformationTime(null,LocalDate.of(2026,3,8),"America/New_York",null,NOW,NOW,false,null);
        Instant boundary=Instant.parse("2026-03-09T04:00:00Z");
        assertFalse(dateOnly.visible(boundary.minusNanos(1),KnowledgeView.PUBLIC));
        assertTrue(dateOnly.visible(boundary,KnowledgeView.PUBLIC));
        assertFalse(dateOnly.visible(NOW,KnowledgeView.PROVIDER));
        var local=new InformationTime(null,null,"UTC",null,NOW,NOW,true,NOW.plusSeconds(1));
        assertFalse(local.visible(NOW,KnowledgeView.SYSTEM));
        assertTrue(local.visible(NOW.plusSeconds(1),KnowledgeView.SYSTEM));
        assertFalse(local.visible(NOW.plusSeconds(1),KnowledgeView.PUBLIC));
        assertFalse(local.visible(NOW.plusSeconds(1),KnowledgeView.PROVIDER));
    }
}
