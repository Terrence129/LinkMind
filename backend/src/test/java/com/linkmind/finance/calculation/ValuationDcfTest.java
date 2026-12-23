package com.linkmind.finance.calculation;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static java.math.BigDecimal.*;
import static java.math.RoundingMode.HALF_EVEN;
import static org.junit.jupiter.api.Assertions.*;

class ValuationDcfTest {
    private static BigDecimal d(String value) { return new BigDecimal(value); }

    @Test void fiveYearScenariosMatchIndependentBackwardValuation() {
        scenario("50 55 60 65 70","0.11","0","217.91","377.65","595.57","5.26","63.4");
        scenario("70 80 90 100 110","0.10","0.02","333.97","870.84","1204.82","11.35","72.3");
        scenario("90 105 120 135 150","0.09","0.03","456.73","1673.57","2130.31","20.60","78.6");
    }

    private void scenario(String path,String r,String g,String explicit,String terminal,String ev,String price,String share) {
        var flows=Stream.of(path.split(" ")).map(BigDecimal::new).toList();
        var result=ValuationDcf.discount(flows,d(r),d(g),null);
        var precision=new MathContext(50);
        var backward=flows.getLast().multiply(ONE.add(d(g))).divide(d(r).subtract(d(g)),precision);
        for (var amount:flows.reversed()) backward=backward.add(amount).divide(ONE.add(d(r)),precision);
        assertTrue(backward.subtract(result.total()).abs().compareTo(d("1E-29"))<0);
        assertEquals(d(explicit),result.explicit().setScale(2,HALF_EVEN));
        assertEquals(d(terminal),result.terminal().setScale(2,HALF_EVEN));
        assertEquals(d(ev),result.total().setScale(2,HALF_EVEN));
        assertEquals(d(price),result.total().subtract(d("70")).movePointLeft(2).setScale(2,HALF_EVEN));
        assertEquals(d(share),result.terminal().movePointRight(2).divide(result.total(),1,HALF_EVEN));
    }

    @Test void perpetualLevelCashIsIndependentOfTheNumberOfExplicitYears() {
        for (int years=1;years<=20;years++) {
            var flows=Collections.nCopies(years,d("100"));
            var result=ValuationDcf.discount(flows,d("0.1"),ZERO,null);
            assertTrue(result.total().subtract(d("1000")).abs().compareTo(d("1E-29"))<0);
            var root=ValuationDcf.reverse(flows,null,ZERO,null,d("1000"),d("0.02"),d("0.25"));
            assertTrue(root.lower().compareTo(d("0.1"))<=0);
            assertTrue(root.upper().compareTo(d("0.1"))>=0);
            assertTrue(root.residual().abs().compareTo(d("1E-21"))<=0);
        }
    }

    @Test void growthIsSolvedWithTheSameTerminalAssumptionAsForwardValuation() {
        var flows=List.of(d("100"));
        // PV = (100+104/(10%-2%))/1.1. The stable year differs from last year grown by 2%.
        var target=d("1400").divide(d("1.1"),MathContext.DECIMAL128);
        var root=ValuationDcf.reverse(flows,d("0.10"),null,d("104"),target,d("-0.05"),d("0.08"));
        assertEquals(d("0.02"),root.value().setScale(2,HALF_EVEN));
        assertTrue(root.residual().abs().compareTo(d("1E-20"))<0);
    }

    @Test void multipleRootsOrNoRootOrInvalidSteadyStateNeverProduceAPointEstimate() {
        var mixed=List.of(d("900"),d("-2000"),d("100"));
        // V(1%)>60, V(50%)<60, V(200%)>60
        assertEquals("monotonicity_unproven_possible_multiple_roots",assertThrows(IllegalArgumentException.class,
                ()->ValuationDcf.reverse(mixed,null,ZERO,null,d("60"),d("0.01"),d("2"))).getMessage());
        var level=List.of(d("100"));
        assertEquals("no_root_in_interval",assertThrows(IllegalArgumentException.class,
                ()->ValuationDcf.reverse(level,null,ZERO,null,d("1000"),d("0.15"),d("0.3"))).getMessage());
        assertThrows(IllegalArgumentException.class,()->ValuationDcf.discount(level,d("0.1"),d("0.1"),null));
        assertThrows(IllegalArgumentException.class,()->ValuationDcf.discount(level,d("0.1"),d("0.2"),null));
        assertThrows(IllegalArgumentException.class,()->ValuationDcf.discount(List.of(ONE.negate()),d("0.1"),ZERO,null));
        assertThrows(IllegalArgumentException.class,()->ValuationDcf.discount(level,d("0.1"),ZERO,ZERO));
    }
}
