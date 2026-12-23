package com.linkmind.finance.calculation;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static java.math.BigDecimal.ONE;
import static java.math.MathContext.DECIMAL128;

/** Equal year-end periods. A null next flow explicitly selects the converged last-year convention. */
public final class ValuationDcf {
    private ValuationDcf() {}

    /** Both axes use these same shifts from the effective assumptions, including any scenario overrides. */
    public enum Shift {
        DOWN(-100,"Minus100"), BASE(0,"Base"), UP(100,"Plus100");

        private final BigDecimal change;
        private final String key;
        Shift(int basisPoints,String key) {
            this.change=BigDecimal.valueOf(basisPoints,4);
            this.key=key;
        }

        public BigDecimal apply(BigDecimal value) { return value.add(change); }
        public String cell(Shift growth) { return "sensitivity.r"+key+".g"+growth.key; }
    }

    public record Present(BigDecimal explicit,BigDecimal terminal,BigDecimal total,
                          BigDecimal nextCash,BigDecimal terminalValue) {}
    public record Year(BigDecimal factor,BigDecimal present) {}
    public record Schedule(List<Year> years,Present valuation) {}
    record Root(BigDecimal value,BigDecimal lower,BigDecimal upper,BigDecimal residual) {}

    public static Present discount(List<BigDecimal> flows,BigDecimal rate,BigDecimal growth,BigDecimal stableNext) {
        return periods(flows,rate).discount(growth,stableNext);
    }

    /** Collect the unrounded terms only when the owner opens a cell's evidence. */
    public static Schedule schedule(List<BigDecimal> flows,BigDecimal rate,BigDecimal growth,BigDecimal stableNext) {
        var years=new ArrayList<Year>();
        var value=periods(flows,rate,years).discount(growth,stableNext);
        return new Schedule(List.copyOf(years),value);
    }

    /** All growth cells in a row share the same explicit period. An invalid terminal need not hide it. */
    record Periods(BigDecimal explicit,BigDecimal rate,BigDecimal last,BigDecimal denominator) {
        Present discount(BigDecimal growth,BigDecimal stableNext) {
            if (growth.compareTo(ONE.negate())<=0) throw new IllegalArgumentException("growth_below_floor");
            if (rate.compareTo(growth)<=0) throw new IllegalArgumentException("require_positive_rate_above_growth");
            var next=stableNext==null?last.multiply(ONE.add(growth)):stableNext;
            if (next.signum()<=0) throw new IllegalArgumentException("non_positive_stable_cash_flow");
            var end=next.divide(rate.subtract(growth),DECIMAL128);
            var terminal=end.divide(denominator,DECIMAL128);
            return new Present(explicit,terminal,explicit.add(terminal),next,end);
        }
    }

    static Periods periods(List<BigDecimal> flows,BigDecimal rate) {
        return periods(flows,rate,null);
    }

    private static Periods periods(List<BigDecimal> flows,BigDecimal rate,List<Year> years) {
        if (flows.isEmpty() || flows.size()>20) throw new IllegalArgumentException("forecast_years");
        if (rate.signum()<=0) throw new IllegalArgumentException("non_positive_rate");
        var factor=ONE.add(rate);
        var explicit=BigDecimal.ZERO;
        var denominator=ONE;
        for (int i=0;i<flows.size();i++) {
            denominator=factor.pow(i+1,DECIMAL128);
            var pv=flows.get(i).divide(denominator,DECIMAL128);
            if (years!=null) years.add(new Year(ONE.divide(denominator,DECIMAL128),pv));
            explicit=explicit.add(pv,DECIMAL128);
        }
        return new Periods(explicit,rate,flows.getLast(),denominator);
    }

    /** Only solve for one unknown, on an economically valid interval with a proven monotone price. */
    static Root reverse(List<BigDecimal> flows,BigDecimal rate,BigDecimal growth,BigDecimal stableNext,
                        BigDecimal target,BigDecimal lower,BigDecimal upper) {
        if ((rate==null)==(growth==null) || lower.compareTo(upper)>=0 || target.signum()<=0)
            throw new IllegalArgumentException("require_one_unknown_bounds_and_positive_target");
        UnaryOperator<BigDecimal> residual=x->discount(flows,rate==null?x:rate,growth==null?x:growth,stableNext)
                .total().subtract(target);
        var left=residual.apply(lower);
        var right=residual.apply(upper);
        // With positive steady cash, price always increases with g. Negative early cash can reverse dP/dr.
        if (rate==null && !decreasing(flows,growth,stableNext,lower,upper))
            throw new IllegalArgumentException("monotonicity_unproven_possible_multiple_roots");
        if (left.signum()==0) return new Root(lower,lower,lower,left);
        if (right.signum()==0) return new Root(upper,upper,upper,right);
        if (left.signum()==right.signum()) throw new IllegalArgumentException("no_root_in_interval");
        var tolerance=target.movePointLeft(24);
        for (int i=0;i<160;i++) {
            var mid=lower.add(upper).divide(BigDecimal.TWO,DECIMAL128);
            var error=residual.apply(mid);
            if (error.signum()==0) return new Root(mid,mid,mid,error);
            if (error.signum()==left.signum()) lower=mid;
            else upper=mid;
            if (upper.subtract(lower).compareTo(ONE.movePointLeft(24))<=0 && error.abs().compareTo(tolerance)<=0)
                return new Root(mid,lower,upper,error);
        }
        throw new IllegalArgumentException("root_not_converged");
    }

    // Lower bound of -dP/dr times the positive (1+r)^(n+1) (r-g)^2. Use exact products for the sign test.
    private static boolean decreasing(List<BigDecimal> flows,BigDecimal g,BigDecimal stableNext,
                                      BigDecimal low,BigDecimal high) {
        int n=flows.size();
        var next=stableNext==null?flows.getLast().multiply(ONE.add(g)):stableNext;
        var bound=next.multiply(ONE.add(low).add(low.subtract(g).multiply(BigDecimal.valueOf(n))));
        for (int t=1;t<=n;t++) {
            var amount=flows.get(t-1);
            var r=amount.signum()<0?high:low;
            bound=bound.add(amount.multiply(BigDecimal.valueOf(t))
                    .multiply(ONE.add(r).pow(n-t)).multiply(r.subtract(g).pow(2)));
        }
        return bound.signum()>0;
    }
}
