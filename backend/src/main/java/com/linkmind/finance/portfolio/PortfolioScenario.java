package com.linkmind.finance.portfolio;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static com.linkmind.finance.portfolio.Portfolio.*;
import static java.math.BigDecimal.ONE;
import static java.math.RoundingMode.HALF_EVEN;

/** Immutable experiment. Only the result owner may persist the approved base and overlay references. */
public record PortfolioScenario(Portfolio portfolio, Market base, List<Shock> shocks) {
    public enum Policy { keep, end, reapply }
    public enum Factor { price, fx, quantity, cash }
    public enum Change { relative, absolute }
    record Target(String ref, Factor factor) {}

    public record Shock(String targetRef, Factor factor, Change change, BigDecimal value, String unit) {
        public Shock {
            check(factor!=null && change!=null && targetRef!=null && unit!=null,"invalid_shock");
            number(value);
            if (factor==Factor.price || factor==Factor.quantity)
                check(targetRef.matches("[A-Z0-9]{4}"),"invalid_market");
            else requireCurrency(targetRef);
            if (change==Change.relative) {
                check(unit.equals("ratio") && value.compareTo(ONE.negate())>=0,"invalid_relative");
                check(factor!=Factor.fx || value.compareTo(ONE.negate())>0,"invalid_fx");
            } else if (factor==Factor.quantity) check(unit.equals("share"),"invalid_unit");
            else requireCurrency(unit);
        }

        Target target() { return new Target(targetRef,factor); }

        BigDecimal adjust(BigDecimal initial) {
            return change==Change.relative ? initial.multiply(ONE.add(value)) : initial.add(value);
        }

        Shock after(Shock previous) {
            check(change==previous.change && unit.equals(previous.unit),"incompatible_shocks");
            var combined=change==Change.relative ? adjust(ONE.add(previous.value)).subtract(ONE)
                    : value.add(previous.value);
            return new Shock(targetRef,factor,change,combined.stripTrailingZeros(),unit);
        }

        @Override public String toString() { return "Shock[private]"; }
    }

    public PortfolioScenario {
        check(portfolio!=null && base!=null && !base.asOf().isBefore(portfolio.asOf()),"market_precedes_portfolio");
        shocks=List.copyOf(shocks);
        unique(shocks);
    }

    private static Map<Target,Shock> unique(List<Shock> values) {
        check(values.size()<=64,"shock_count");
        var result=new LinkedHashMap<Target,Shock>();
        for (var shock:values) check(result.put(shock.target(),shock)==null,"duplicate_shock");
        return result;
    }

    /** Replace the named factors unless the user explicitly requested compounding. Never update custody rows. */
    public PortfolioScenario apply(List<Shock> changes,boolean compound,boolean hidden) {
        check(!changes.isEmpty(),"missing_shock");
        if (hidden) {
            requireRelative();
            for (var change:changes) {
                check(change.change==Change.relative,"absolute_hidden");
                check(change.value.stripTrailingZeros().scale()<=4,"excess_hidden_precision");
            }
        }
        var next=unique(shocks);
        unique(changes).forEach((target,shock)->{
            if (compound && next.containsKey(target)) shock=shock.after(next.get(target));
            next.put(target,shock);
        });
        var scenario=new PortfolioScenario(portfolio,base,List.copyOf(next.values()));
        if (hidden) scenario.requireRelative();
        check(scenario.value().net!=null,"incomplete_market");
        if (next.values().removeIf(s->s.value.signum()==0))
            return new PortfolioScenario(portfolio,base,List.copyOf(next.values()));
        return scenario;
    }

    public PortfolioScenario end() {
        return shocks.isEmpty() ? this : new PortfolioScenario(portfolio,base,List.of());
    }

    public record Refresh(PortfolioScenario head, PortfolioScenario inspected) {}

    /** A keep inspection has no publishable head change. The caller still has to CAS the original revision. */
    public Refresh refresh(Portfolio current,Market next,Policy policy,boolean requireRealtime) {
        check(portfolio.equals(current),"portfolio_changed");
        check(shocks.isEmpty() || policy!=null,"scenario_policy_required");
        check(next!=null && next.asOf().isAfter(base.asOf()),"market_not_newer");
        var inspected=new PortfolioScenario(portfolio,next,policy==Policy.reapply ? shocks : List.of());
        var fresh=inspected.value();
        check(fresh.net!=null,"incomplete_market");
        check(fresh.freshness==Delay.realtime || (!requireRealtime && fresh.freshness==Delay.snapshot),
                "freshness_unavailable");
        PortfolioValuation.requireNewObservations(portfolio,base,next);
        return new Refresh(policy==Policy.keep ? this : inspected,inspected);
    }

    public record Lot(UUID instrument, String group, String currency, BigDecimal amount) {
        @Override public String toString() { return "Lot[private]"; }
    }
    public record Observation(String group, Instant observedAt, Instant receivedAt, String zone, String session,
                              Delay delayStatus) {}
    public record Value(BigDecimal net, int covered, int count, List<Lot> lots, Delay freshness,
                        List<Observation> observations, Set<String> gaps) {
        public Value {
            lots=List.copyOf(lots);
            observations=List.copyOf(observations);
            gaps=Set.copyOf(gaps);
        }

        Map<String,BigDecimal> groups() {
            var amounts=new TreeMap<String,BigDecimal>();
            for (var lot:lots) amounts.merge(lot.group,lot.amount,BigDecimal::add);
            return amounts;
        }

        boolean positive() { return net!=null && net.signum()>0; }
        @Override public String toString() { return "Value[private]"; }
    }

    public Value value() {
        return new PortfolioValuation(portfolio,base,unique(shocks)).calculate();
    }

    public record Weight(String group, String weight) {}
    public record Hidden(String change, List<Weight> weights, int covered, int count, Delay freshness,
                         List<Observation> observations) {}

    private void requireRelative() {
        for (var shock:shocks) {
            check(shock.change==Change.relative,"absolute_hidden");
            if (shock.factor==Factor.price || shock.factor==Factor.quantity)
                check(!PortfolioValuation.marketGroup(shock.targetRef).equals("OTHER"),"unsupported_group");
        }
    }

    /** Hidden projections contain rounded decimal ratios only. Do not serialize Value, Lot or Market instead. */
    public Hidden hidden(Market compareTo) {
        requireRelative();
        Value result=value();
        var weights=new ArrayList<Weight>();
        String change=null;
        if (result.positive()) {
            result.groups().forEach((group,amount)->weights.add(new Weight(group,rate(amount,result.net))));
            if (compareTo!=null || !shocks.isEmpty()) {
                var before=compareTo==null ? end() : new PortfolioScenario(portfolio,compareTo,List.of());
                Value previous=before.value();
                if (previous.positive()) change=rate(result.net.subtract(previous.net),previous.net);
            }
        }
        return new Hidden(change,List.copyOf(weights),result.covered,result.count,result.freshness,result.observations);
    }

    static String rate(BigDecimal numerator,BigDecimal denominator) {
        return numerator.divide(denominator,4,HALF_EVEN).toPlainString();
    }

    /** Owner-only aggregate details for the device holding a current reveal grant. */
    public record Amount(String group, String value) {
        @Override public String toString() { return "Amount[private]"; }
    }
    public record Amounts(String net, String currency, List<Amount> groups) {
        @Override public String toString() { return "Amounts[private]"; }
    }

    public Amounts amounts() {
        var result=value();
        var groups=new ArrayList<Amount>();
        result.groups().forEach((group,amount)->groups.add(new Amount(group,amount.setScale(2,HALF_EVEN).toPlainString())));
        return new Amounts(result.net==null ? null : result.net.setScale(2,HALF_EVEN).toPlainString(),
                portfolio.baseCurrency(),List.copyOf(groups));
    }

    @Override public String toString() { return "PortfolioScenario[private]"; }
}
