package com.linkmind.finance.portfolio;

import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioExposure.*;
import com.linkmind.finance.portfolio.PortfolioPerformance.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class PortfolioPerformanceTest {
    private static final Instant START=Instant.parse("2020-03-01T00:00:00Z");
    private static final UUID FUND=new UUID(0,1), STOCK=new UUID(0,2), OTHER=new UUID(0,3);

    private static Instant day(int n) { return START.plusSeconds(n*86400L); }
    private static Entry entry(int day,Flow kind,int amount,Integer before) {
        return new Entry(day(day),kind,valueOf(amount),"CNY",null,before==null ? null : valueOf(before));
    }
    private static Returns performance(Entry... entries) {
        return PortfolioPerformance.evaluate("CNY",ZoneOffset.UTC,List.of(entries),true);
    }

    private static Tick tick(int day) {
        return new Tick("fixture",day(day),day(day),"UTC","regular",Delay.snapshot);
    }

    @Test void act365UsesInvestorSignsAndOnlyExternalFlowsSplitTimeWeightedReturns() {
        var opening=entry(0,Flow.opening,100,null);
        var deposit=entry(365,Flow.deposit,110,110);
        var closing=entry(730,Flow.closing,198,null);
        var result=performance(closing,opening,deposit);
        assertTrue(result.gaps().isEmpty());
        assertEquals(0,new BigDecimal("-0.01").compareTo(result.twr()));
        assertEquals(-0.0392,result.mwr().doubleValue(),0.00005);
        double factor=1+result.mwr().doubleValue();
        assertEquals(0,-100-110/factor+198/(factor*factor),1e-12);
        assertEquals(result,performance(opening,entry(100,Flow.dividend,2,null),entry(199,Flow.fee,1,null),
                entry(400,Flow.trade,100,null),deposit,closing));
        assertEquals(Set.of("incomplete_ledger"),
                PortfolioPerformance.evaluate("CNY",ZoneOffset.UTC,List.of(opening,closing),false).gaps());
        var unknown=performance(opening,entry(365,Flow.deposit,110,null),closing);
        assertNull(unknown.twr());
        assertEquals(result.mwr(),unknown.mwr());
        assertEquals(Set.of("missing_pre_flow_value"),unknown.gaps());
    }

    @Test void moneyWeightedReturnDoesNotChooseBetweenMultipleRoots() {
        // -100 + 230/(1+r) - 132/(1+r)^2 has valid roots 10% and 20%.
        var opening=entry(0,Flow.opening,100,null);
        var withdrawal=entry(365,Flow.withdrawal,230,400);
        var last=new Entry(day(730).plusSeconds(1),Flow.closing,valueOf(100),"CNY",null,null);
        var multiple=performance(opening,withdrawal,entry(730,Flow.deposit,232,170),last);
        assertNull(multiple.mwr());
        assertEquals(Set.of("multiple_mwr_roots"),multiple.gaps());
        var none=performance(opening,withdrawal,entry(730,Flow.deposit,250,170),last);
        assertNull(none.mwr());
        assertEquals(Set.of("no_mwr_root"),none.gaps());
        var shortPeriod=performance(opening,entry(90,Flow.closing,103,null));
        assertEquals(Set.of("short_annualization_period"),shortPeriod.gaps());
        assertNull(shortPeriod.mwr());
        assertEquals(0.03,shortPeriod.twr().doubleValue(),1e-12);
    }

    @Test void foreignDepositNeedsTheCashFlowDateFxAndPersonalDocumentsAreReconstructionOnly() {
        var opening=entry(0,Flow.opening,100,null);
        var closing=entry(730,Flow.closing,198,null);
        var fx=new Fx("CNY","HKD",valueOf(2),tick(365));
        var deposit=new Entry(day(365),Flow.deposit,valueOf(220),"HKD",fx,valueOf(110));
        var equivalent=performance(opening,entry(365,Flow.deposit,110,110),closing);
        assertEquals(equivalent,performance(opening,deposit,closing));
        for (int i:List.of(364,366)) {
            var bad=new Entry(day(365),Flow.deposit,valueOf(220),"HKD",new Fx("CNY","HKD",valueOf(2),tick(i)),
                    valueOf(110));
            var gap=performance(opening,bad,closing);
            assertEquals(Set.of("missing_flow_fx"),gap.gaps());
            assertNull(gap.mwr());
            assertNull(gap.twr());
        }
        var cash=new Position(FUND,Kind.cash,null,null,null,valueOf(198),"CNY",null,null);
        var portfolio=new Portfolio(OTHER,day(730),"CNY",List.of(cash),List.of(opening,deposit,closing),List.of());
        var reconstructed=PortfolioPerformance.reconstruct(portfolio,ZoneOffset.UTC);
        assertEquals(Set.of("user_reconstruction"),reconstructed.gaps());
        assertEquals(equivalent.twr(),reconstructed.twr());
        assertThrows(IllegalArgumentException.class,()->new Portfolio(OTHER,day(50),"CNY",List.of(cash),
                List.of(opening,deposit,closing),List.of()));
    }

    @Test void replaceOnlyTheFundLayerAndKeepUnknownConstituentsAndDisclosureDate() {
        var positions=List.of(new Position(FUND,Kind.security,FUND,"XHKG",TEN,null,"HKD",START,null),
                new Position(STOCK,Kind.security,STOCK,"XSHG",TEN,null,"CNY",START,null));
        var part=new Part(STOCK,new BigDecimal("0.60"));
        var fund=new Fund(FUND,day(1),List.of(part,new Part(OTHER,new BigDecimal("0.10"))));
        var portfolio=new Portfolio(OTHER,day(10),"CNY",positions,List.of(),List.of(fund));
        var quote=new Quote(FUND,"HKD",valueOf(125),ONE,START,tick(10));
        var ordinary=new Quote(STOCK,"CNY",valueOf(100),ONE,START,tick(10));
        var fx=new Fx("HKD","CNY",new BigDecimal("0.80"),tick(10));
        var market=new Market(day(10),List.of(quote,ordinary),List.of(fx),List.of());
        var scenario=new PortfolioScenario(portfolio,market,List.of());
        var reference=Map.of(STOCK,new Classification(STOCK,"CNY","tech","CN","rates"),
                OTHER,new Classification(OTHER,"USD","retail","US","rates"));
        var industry=PortfolioExposure.analyze(scenario,Dimension.industry,reference);
        assertEquals(Map.of("tech","0.8000","retail","0.0500","UNKNOWN","0.1500"),industry.weights());
        assertEquals(Map.of(FUND,day(1)),industry.disclosures());
        assertEquals(Set.of("partial_exposure"),industry.gaps());
        var currency=PortfolioExposure.analyze(scenario,Dimension.currency,reference);
        assertEquals(Map.of("CNY","0.8000","USD","0.0500","UNKNOWN","0.1500"),currency.weights());
        var risk=PortfolioExposure.analyze(scenario,Dimension.factor,reference);
        assertEquals(Map.of("rates","0.8500","UNKNOWN","0.1500"),risk.weights());
        assertThrows(IllegalArgumentException.class,()->new Fund(FUND,day(1),List.of(part,new Part(OTHER,ONE))));
        assertThrows(IllegalArgumentException.class,()->new Fund(FUND,day(1),List.of(part,part)));
        assertThrows(IllegalArgumentException.class,()->new Portfolio(OTHER,START,"CNY",positions,List.of(),List.of(fund)));
    }
}
