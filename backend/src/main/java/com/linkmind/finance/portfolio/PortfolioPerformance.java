package com.linkmind.finance.portfolio;

import com.linkmind.finance.portfolio.Portfolio.Delay;
import com.linkmind.finance.portfolio.Portfolio.Fx;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.linkmind.finance.portfolio.Portfolio.*;
import static java.math.BigDecimal.*;
import static java.math.MathContext.DECIMAL128;

/** Returns from a complete authorized ledger, never extrapolated from two portfolio snapshots. */
public final class PortfolioPerformance {
    private PortfolioPerformance() {}

    public enum Flow { opening, deposit, withdrawal, dividend, fee, trade, closing }

    /** Amounts are positive magnitudes. before is the portfolio NAV in base currency immediately before an external flow. */
    public record Entry(Instant at, Flow kind, BigDecimal amount, String currency, Fx fx, BigDecimal before) {
        public Entry {
            requireCurrency(currency);
            check(at!=null && kind!=null && number(amount).signum()>=0,"invalid_flow");
            if (before!=null) {
                number(before);
                check(kind==Flow.deposit || kind==Flow.withdrawal,"unexpected_pre_flow_value");
            }
        }

        private BigDecimal convert(String base,ZoneId zone) {
            if (currency.equals(base)) {
                check(fx==null,"unexpected_fx");
                return amount;
            }
            if (fx==null || fx.tick().delayStatus()==Delay.stale || fx.tick().observedAt().isAfter(at)
                    || !fx.tick().observedAt().atZone(zone).toLocalDate().equals(at.atZone(zone).toLocalDate()))
                return null;
            if (fx.from().equals(currency) && fx.to().equals(base)) return amount.multiply(fx.rate());
            if (fx.from().equals(base) && fx.to().equals(currency)) return amount.divide(fx.rate(),DECIMAL128);
            return null;
        }

        @Override public String toString() { return "Entry[private]"; }
    }

    public record Returns(BigDecimal twr, BigDecimal mwr, Set<String> gaps) {
        public Returns { gaps=Set.copyOf(gaps); }
        @Override public String toString() { return "Returns[private]"; }
    }

    /** Personal imports support reconstruction, without establishing actual brokerage performance. */
    public static Returns reconstruct(Portfolio portfolio,ZoneId zone) {
        var result=calculate(portfolio.baseCurrency(),zone,portfolio.ledger());
        var gaps=new TreeSet<>(result.gaps);
        gaps.add("user_reconstruction");
        return new Returns(result.twr,result.mwr,gaps);
    }

    public static Returns evaluate(String currency,ZoneId zone,List<Entry> ledger,boolean complete) {
        return complete ? calculate(currency,zone,ledger) : unavailable("incomplete_ledger");
    }

    private static Returns calculate(String currency,ZoneId zone,List<Entry> ledger) {
        requireCurrency(currency);
        check(zone!=null && ledger.size()<=10000,"invalid_ledger");
        var rows=ledger.stream().sorted(Comparator.comparing(Entry::at)).toList();
        if (rows.size()<2 || rows.getFirst().kind!=Flow.opening || rows.getLast().kind!=Flow.closing)
            return unavailable("missing_valuation");
        var origin=rows.getFirst().at.atZone(zone).toLocalDate();
        var last=rows.getLast().at.atZone(zone).toLocalDate();
        long days=ChronoUnit.DAYS.between(origin,last);
        if (days>36525) return unavailable("unsupported_horizon");
        var flows=new TreeMap<Integer,BigDecimal>();
        var gaps=new TreeSet<String>();
        var after=rows.getFirst().convert(currency,zone);
        if (after==null) return unavailable("missing_flow_fx");
        if (after.signum()<=0) return unavailable("nonpositive_opening");
        flows.put(0,after.negate());
        var growth=ONE;
        var previous=rows.getFirst().at;
        for (int i=1;i<rows.size();i++) {
            var row=rows.get(i);
            // Retained dividends, charges and purchases already affect the NAV. Never count them as subscriptions.
            if (row.kind==Flow.dividend || row.kind==Flow.fee || row.kind==Flow.trade) continue;
            check(row.kind!=Flow.opening && (row.kind==Flow.closing)==(i==rows.size()-1),"duplicate_valuation");
            check(row.at.isAfter(previous),"ambiguous_flow_order");
            previous=row.at;
            var amount=row.convert(currency,zone);
            if (amount==null) return unavailable("missing_flow_fx");
            var day=(int)ChronoUnit.DAYS.between(origin,row.at.atZone(zone).toLocalDate());
            var investor=row.kind==Flow.deposit ? amount.negate() : amount;
            flows.merge(day,investor,BigDecimal::add);
            var before=row.kind==Flow.closing ? amount : row.before;
            if (before==null) gaps.add("missing_pre_flow_value");
            else if (before.signum()<0 || after.signum()<=0) gaps.add("nonpositive_nav");
            else if (gaps.isEmpty()) {
                growth=growth.multiply(before,DECIMAL128).divide(after,DECIMAL128);
                after=before.subtract(investor);
            }
        }
        var twr=gaps.isEmpty() ? growth.subtract(ONE) : null;
        BigDecimal mwr=null;
        if (days<365) gaps.add("short_annualization_period");
        else {
            flows.values().removeIf(v->v.signum()==0);
            if (flows.isEmpty()) gaps.add("indeterminate_mwr");
            else {
                try {
                    var roots=positiveRoots(flows,0);
                    if (roots.isEmpty()) gaps.add("no_mwr_root");
                    else if (roots.size()>1) gaps.add("multiple_mwr_roots");
                    else {
                        var rate=ONE.divide(roots.getFirst().pow(365,DECIMAL128),DECIMAL128).subtract(ONE,DECIMAL128);
                        if (rate.compareTo(ONE.negate())>0) mwr=rate;
                        else gaps.add("unresolved_mwr");
                    }
                } catch (ArithmeticException unresolved) {
                    gaps.add("unresolved_mwr");
                }
            }
        }
        return new Returns(twr,mwr,gaps);
    }

    private static Returns unavailable(String gap) { return new Returns(null,null,Set.of(gap)); }

    // ACT/365. With x=(1+r)^(-1/365), NPV is a sparse polynomial in x>0.
    // A single sign change guarantees one root. Otherwise isolate each monotone interval at derivative roots.
    private static List<BigDecimal> positiveRoots(TreeMap<Integer,BigDecimal> terms,int depth) {
        int changes=0;
        int sign=terms.firstEntry().getValue().signum();
        for (var coefficient:terms.values()) {
            if (coefficient.signum()!=sign) changes++;
            sign=coefficient.signum();
        }
        if (changes==0) return List.of();
        if (depth>20 || terms.size()>1024 || (depth+1)*terms.size()>1024) throw new ArithmeticException();
        int offset=terms.firstKey();
        var points=new ArrayList<BigDecimal>();
        if (changes>1) {
            var derivative=new TreeMap<Integer,BigDecimal>();
            terms.forEach((day,coefficient)->{
                int power=day-offset;
                if (power>0) derivative.put(power-1,coefficient.multiply(valueOf(power)));
            });
            points.addAll(positiveRoots(derivative,depth+1));
        }

        var upper=points.isEmpty() ? ONE : points.getLast().max(ONE);
        while (evaluateAt(terms,upper)!=sign) {
            if (upper.precision()-upper.scale()>160) throw new ArithmeticException();
            upper=upper.multiply(TWO);
        }
        points.add(upper);
        var result=new ArrayList<BigDecimal>();
        var left=ZERO;
        int start=terms.firstEntry().getValue().signum();
        for (var point:points) {
            int finish=evaluateAt(terms,point);
            if (finish==0) throw new ArithmeticException(); // tangent or numerically indistinguishable roots
            if (start!=finish) {
                var right=point;
                for (int i=0;i<720;i++) {
                    var middle=left.add(right).divide(TWO,DECIMAL128);
                    int direction=evaluateAt(terms,middle);
                    if (direction==0) { left=right=middle; break; }
                    if (direction==start) left=middle;
                    else right=middle;
                    if (right.subtract(left).compareTo(right.scaleByPowerOfTen(-30))<=0) break;
                }
                if (right.subtract(left).compareTo(right.scaleByPowerOfTen(-26))>0) throw new ArithmeticException();
                result.add(left.add(right).divide(TWO,DECIMAL128));
            }
            left=point;
            start=finish;
        }
        return result;
    }

    private static int evaluateAt(TreeMap<Integer,BigDecimal> terms,BigDecimal x) {
        var sum=ZERO;
        var size=ZERO;
        for (var term:terms.entrySet()) {
            var factor=x.pow(term.getKey()-terms.firstKey(),DECIMAL128);
            var value=term.getValue().multiply(factor,DECIMAL128);
            sum=sum.add(value,DECIMAL128);
            size=size.add(value.abs(),DECIMAL128);
        }
        return sum.abs().compareTo(size.scaleByPowerOfTen(-28))<=0 ? 0 : sum.signum();
    }
}
