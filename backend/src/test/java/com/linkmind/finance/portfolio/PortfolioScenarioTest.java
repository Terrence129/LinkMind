package com.linkmind.finance.portfolio;

import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioScenario.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class PortfolioScenarioTest {
    private static final UUID CN=new UUID(0,1), HK=new UUID(0,2), P7=new UUID(0,7);
    private static final Instant T0=Instant.parse("2026-06-10T02:00:00Z"), T1=T0.plusSeconds(300);
    private static final Instant ANCHOR=T0.minusSeconds(86400);
    private static final String PRIVATE="private-probe-7816";
    private static final Shock SHOCK=new Shock("XHKG",Factor.price,Change.relative,new BigDecimal("0.10"),"ratio");

    private static Tick tick(Instant time,Delay status) {
        return new Tick(PRIVATE,time,time,"Asia/Shanghai",PRIVATE,status);
    }

    private static Position shares(UUID lot,UUID instrument,String market,long quantity,String currency) {
        return new Position(lot,Kind.security,instrument,market,valueOf(quantity),null,currency,ANCHOR,valueOf(81234));
    }

    private static Portfolio positions(long quantity) {
        return new Portfolio(P7,T0,"CNY",List.of(shares(CN,CN,"XSHG",quantity,"CNY"),
                shares(HK,HK,"XHKG",quantity,"HKD")));
    }

    private static Market market(Instant time, long hkPrice,String rate,Delay delay) {
        return new Market(time,List.of(new Quote(CN,"CNY",valueOf(100),ONE,ANCHOR,tick(time,delay)),
                new Quote(HK,"HKD",valueOf(hkPrice),ONE,ANCHOR,tick(time,delay))),
                List.of(new Fx("HKD","CNY",new BigDecimal(rate),tick(time,delay))),List.of());
    }

    private static final Market B0=market(T0,100,"0.90",Delay.realtime);
    private static final Market B1=market(T1,102,"0.91",Delay.realtime);

    private static PortfolioScenario scenario(long quantity) {
        return new PortfolioScenario(positions(quantity),B0,List.of());
    }

    private static void net(String expected,PortfolioScenario s) {
        assertEquals(0,new BigDecimal(expected).compareTo(s.value().net()));
    }

    @Test void fourRoundsAreIndependentOfRefreshTimeAndNeverMutateTheReadVersion() {
        var s=scenario(10);
        var original=s.portfolio();
        var fingerprint=original.hashCode();
        net("1900",s);
        assertEquals(List.of(new Weight("XHKG","0.4737"),new Weight("XSHG","0.5263")),s.hidden(null).weights());
        assertNull(s.hidden(null).change());
        var hypothetical=s.apply(List.of(SHOCK),false,true);
        net("1990",hypothetical);
        assertEquals("0.0474",hypothetical.hidden(null).change());
        assertEquals(List.of(new Weight("XHKG","0.4975"),new Weight("XSHG","0.5025")),hypothetical.hidden(null).weights());
        assertEquals(hypothetical,hypothetical.apply(List.of(SHOCK),false,true));
        net("2089",hypothetical.apply(List.of(SHOCK),true,true));
        var ended=hypothetical.end();
        net("1900",ended);
        assertSame(ended,ended.end());
        assertSame(B0,ended.base());
        var updated=ended.refresh(original,B1,null,true).head();
        net("1928.20",updated);
        assertEquals("0.4814",updated.hidden(B0).weights().getFirst().weight());
        assertEquals("0.0148",updated.hidden(B0).change());
        assertEquals("1928.20",updated.amounts().net());
        assertSame(original,updated.portfolio());
        assertEquals(fingerprint,original.hashCode());
        assertThrows(UnsupportedOperationException.class,original.positions()::clear);
        assertThrows(UnsupportedOperationException.class,B0.quotes()::clear);
        net("1990",hypothetical);
        net("1900",s);
    }

    @Test void activeRefreshNeedsPolicyAndNeverAcceptsASilentPortfolioOrQuoteReplacement() {
        var s=scenario(10).apply(List.of(SHOCK),false,true);
        var p=s.portfolio();
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,B1,null,true));
        var keep=s.refresh(p,B1,Policy.keep,true);
        assertSame(s,keep.head());
        net("1928.20",keep.inspected());
        net("1928.20",s.refresh(p,B1,Policy.end,true).head());
        net("2021.02",s.refresh(p,B1,Policy.reapply,true).head());
        var p8=new Portfolio(new UUID(0,8),T0,"CNY",p.positions());
        assertThrows(IllegalArgumentException.class,()->s.refresh(p8,B1,Policy.end,true));
        assertThrows(IllegalArgumentException.class,()->s.refresh(positions(70),B1,Policy.end,true));
        for (var status:Delay.values()) {
            if (status==Delay.realtime) continue;
            var next=market(T1,102,"0.91",status);
            assertThrows(IllegalArgumentException.class,()->s.refresh(p,next,Policy.end,true));
            if (status==Delay.snapshot) net("1928.20",s.refresh(p,next,Policy.end,false).head());
        }
        var old=new Market(T1,B0.quotes(),B0.fx(),List.of());
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,old,Policy.end,true));
        var partial=new Market(T1,List.of(B1.quotes().getFirst()),B1.fx(),List.of());
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,partial,Policy.end,true));
        net("1990",s);
    }

    @Test void ratiosHaveFixedPrecisionAndNoAmountOrRawLabelsSurviveWholePortfolioRescaling() {
        var json=new ObjectMapper();
        for (var overlay:List.of(List.<Shock>of(),List.of(SHOCK))) {
            var small=new PortfolioScenario(positions(10),B0,overlay).hidden(null);
            var large=new PortfolioScenario(positions(70),B0,overlay).hidden(null);
            assertEquals(small,large);
            var wire=json.writeValueAsString(small);
            assertEquals(wire,json.writeValueAsString(large));
            for (String forbidden:List.of(PRIVATE,"81234","1900","1990","net","quantity","price","cost",
                    "amount","positionId",HK.toString(),P7.toString())) assertFalse(wire.contains(forbidden));
            for (var w:small.weights()) assertTrue(w.weight().matches("-?[0-9]+[.][0-9]{4}"));
            assertTrue(small.observations().stream().allMatch(o->o.session().equals("unknown")));
        }
        assertFalse(positions(10).toString().contains("81234"));
    }

    @Test void absoluteAndInvalidChangesCannotInferHiddenPrincipal() {
        var s=scenario(10);
        var absolute=new Shock("XHKG",Factor.price,Change.absolute,TEN,"HKD");
        assertThrows(IllegalArgumentException.class,()->s.apply(List.of(absolute),false,true));
        var shown=s.apply(List.of(absolute),false,false);
        net("1990",shown);
        assertThrows(IllegalArgumentException.class,()->shown.hidden(null));
        assertThrows(IllegalArgumentException.class,()->s.apply(List.of(SHOCK,SHOCK),false,true));
        assertThrows(IllegalArgumentException.class,()->s.apply(List.of(new Shock("XNYS",Factor.price,
                Change.relative,ONE,"ratio")),false,true));
        assertThrows(IllegalArgumentException.class,()->s.apply(List.of(new Shock("XHKG",Factor.price,
                Change.absolute,TEN,"USD")),false,false));
        var currency=new Shock("HKD",Factor.fx,Change.relative,new BigDecimal("0.10"),"ratio");
        var fx=s.apply(List.of(currency),false,true);
        net("1990",fx);
        assertNotEquals(fx.shocks(),List.of(SHOCK));
        net("2089",fx.apply(List.of(SHOCK),false,true));
    }

    @Test void missingCoverageAndNonpositiveNetDoNotProduceOverallReturnsOrWeights() {
        var s=scenario(10);
        var incomplete=new PortfolioScenario(s.portfolio(),new Market(T0,B0.quotes(),List.of(),List.of()),List.of());
        assertNull(incomplete.value().net());
        assertEquals(Set.of("missing_fx"),incomplete.value().gaps());
        assertEquals(1,incomplete.hidden(null).covered());
        assertEquals(2,incomplete.hidden(null).count());
        assertEquals(List.of(),incomplete.hidden(null).weights());
        for (long debt:List.of(100L,101L)) {
            var p=new Portfolio(P7,T0,"CNY",List.of(new Position(CN,Kind.cash,null,null,null,valueOf(100),
                    "CNY",null,null),new Position(HK,Kind.liability,null,null,null,valueOf(debt),"CNY",null,null)));
            var cash=new PortfolioScenario(p,B0,List.of());
            net(Long.toString(100-debt),cash);
            assertTrue(cash.hidden(null).weights().isEmpty());
            assertNull(cash.hidden(B0).change());
            net(Long.toString(200-debt),cash.apply(List.of(new Shock("CNY",Factor.cash,
                    Change.relative,ONE,"ratio")),false,true));
        }
    }

    @Test void mirrorsRequireVerifiedSecurityAndIndependentLotsAccumulateWithShortSignAndInvertedFx() {
        var usd=new UUID(0,3);
        var first=shares(CN,HK,"XHKG",10,"HKD");
        var mirror=shares(CN,usd,"XHKG",10,"CNY");
        var shortLot=shares(HK,HK,"XHKG",-2,"HKD");
        var rows=List.of(first,mirror,shortLot);
        assertThrows(IllegalArgumentException.class,()->new Portfolio(P7,T0,"CNY",rows));
        assertThrows(IllegalArgumentException.class,()->Portfolio.fromCustodyViews(P7,T0,"CNY",rows,Map.of()));
        var p=Portfolio.fromCustodyViews(P7,T0,"CNY",rows,Map.of(HK,HK,usd,HK));
        assertEquals(2,p.positions().size());
        var inverse=new Market(T0,B0.quotes(),List.of(new Fx("CNY","HKD",valueOf(2),tick(T0,Delay.snapshot))),
                List.of());
        net("400",new PortfolioScenario(p,inverse,List.of()));
    }

    @Test void splitAndDividendOccurOnlyUponEffectAndCashIsNotExposedToPriceShock() {
        var p=new Portfolio(P7,T0,"CNY",List.of(shares(CN,CN,"XSHG",10,"CNY")));
        var tick=tick(T1,Delay.snapshot);
        var split=new Action(CN,T1,valueOf(2),ZERO,"CNY",tick);
        var after=List.of(new Quote(CN,"CNY",valueOf(50),ONE,T1,tick));
        var market=new Market(T1,after,List.of(),List.of(split));
        net("1000",new PortfolioScenario(p,B0,List.of()));
        net("1000",new PortfolioScenario(p,market,List.of()));
        var missing=new PortfolioScenario(p,new Market(T1,after,List.of(),List.of()),List.of());
        assertNull(missing.value().net());
        var distribution=new Action(CN,T1,valueOf(2),ONE,"CNY",tick);
        var value=new PortfolioScenario(p,new Market(T1,after,List.of(),List.of(distribution)),List.of());
        net("1010",value);
        net("1110",value.apply(List.of(new Shock("XSHG",Factor.price,Change.relative,
                new BigDecimal("0.10"),"ratio")),false,true));
    }

    @Test void newerQuotesCannotDiscardKnownActionsOrChangeTheirMultiplier() {
        var p=new Portfolio(P7,T0,"CNY",List.of(shares(CN,CN,"XSHG",10,"CNY")));
        var split=new Action(CN,T1,valueOf(2),ZERO,"CNY",tick(T1,Delay.snapshot));
        var first=new Quote(CN,"CNY",valueOf(50),ONE,T1,tick(T1,Delay.snapshot));
        var s=new PortfolioScenario(p,new Market(T1,List.of(first),List.of(),List.of(split)),List.of());
        var later=T1.plusSeconds(100);
        var quote=new Quote(CN,"CNY",valueOf(51),ONE,ANCHOR,tick(later,Delay.snapshot));
        var regressed=new Market(later,List.of(quote),List.of(),List.of());
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,regressed,null,false));
        var unitChange=new Quote(CN,"CNY",valueOf(51),TEN,T1,tick(later,Delay.snapshot));
        var newUnit=new Market(later,List.of(unitChange),List.of(),List.of(split));
        assertThrows(IllegalArgumentException.class,()->s.refresh(p,newUnit,null,false));
    }

    @Test void zeroReturnsToBaseAndPrecisionIsEnforcedBeforePreview() {
        var zero=new Shock("XHKG",Factor.price,Change.relative,ZERO,"ratio");
        var s=scenario(10);
        assertEquals(s,s.apply(List.of(zero),false,true));
        assertEquals(s,s.apply(List.of(SHOCK),false,true).apply(List.of(zero),false,true));
        var tooFine=new Shock("XHKG",Factor.price,Change.relative,new BigDecimal("0.00001"),"ratio");
        assertThrows(IllegalArgumentException.class,()->s.apply(List.of(tooFine),false,true));
    }

    @Test void unitAndInformationTimeErrorsAreExplicit() {
        assertThrows(IllegalArgumentException.class,()->new Tick("fixture",T1,T0,"Asia/Hong_Kong","regular",
                Delay.snapshot));
        assertThrows(IllegalArgumentException.class,()->new Market(T0,B1.quotes(),B1.fx(),List.of()));
        assertThrows(IllegalArgumentException.class,()->new Quote(CN,"CNY",ONE,ZERO,ANCHOR,tick(T0,Delay.realtime)));
        assertThrows(IllegalArgumentException.class,()->new Portfolio(P7,T0,"ZZZ",positions(10).positions()));
        assertThrows(IllegalArgumentException.class,()->new Market(T0,B0.quotes(),List.of(B0.fx().getFirst(),
                new Fx("CNY","HKD",ONE,tick(T0,Delay.snapshot))),List.of()));
        assertThrows(IllegalArgumentException.class,()->new Position(CN,Kind.cash,null,null,ONE,TEN,"CNY",null,null));
    }
}
