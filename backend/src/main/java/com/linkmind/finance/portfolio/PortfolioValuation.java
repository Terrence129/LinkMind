package com.linkmind.finance.portfolio;

import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioScenario.*;

import java.math.BigDecimal;
import java.util.*;

import static com.linkmind.finance.portfolio.Portfolio.check;
import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;
import static java.math.MathContext.DECIMAL128;

/** Single-pass valuation of one immutable read. Retain exact finite products until division or display. */
final class PortfolioValuation {
    private static final Set<String> SESSIONS=Set.of("regular","pre","post","closed","auction","unknown");
    private static final List<Delay> DELAYS=List.of(Delay.realtime,Delay.snapshot,Delay.delayed,
            Delay.closed,Delay.suspended,Delay.unknown,Delay.stale);

    private final Portfolio portfolio;
    private final Map<Target,Shock> shocks;
    private final Set<Target> used=new HashSet<>();
    private final Map<UUID,Quote> quotes=new HashMap<>();
    private final Map<String,Fx> rates=new HashMap<>();
    private final Map<UUID,List<Action>> actions=new HashMap<>();
    private final Set<Observation> observations=new LinkedHashSet<>();
    private final List<Lot> lots=new ArrayList<>();
    private final Set<String> gaps=new TreeSet<>();

    PortfolioValuation(Portfolio portfolio,Market market,Map<Target,Shock> shocks) {
        this.portfolio=portfolio;
        this.shocks=shocks;
        for (var quote:market.quotes()) quotes.put(quote.instrument(),quote);
        for (var fx:market.fx()) {
            if (fx.to().equals(portfolio.baseCurrency())) rates.put(fx.from(),fx);
            if (fx.from().equals(portfolio.baseCurrency())) rates.put(fx.to(),fx);
        }
        for (var action:market.actions()) {
            if (!action.effectiveAt().isAfter(market.asOf()))
                actions.computeIfAbsent(action.instrument(),id->new ArrayList<>()).add(action);
        }
        actions.values().forEach(rows->rows.sort(Comparator.comparing(Action::effectiveAt)));
    }

    Value calculate() {
        int covered=0;
        for (var row:portfolio.positions()) {
            String gap=value(row);
            if (gap==null) covered++;
            else gaps.add(gap);
        }
        check(used.size()==shocks.size(),"unknown_target");
        var net=gaps.isEmpty() ? lots.stream().map(Lot::amount).reduce(ZERO,BigDecimal::add) : null;
        var freshness=observations.stream().map(Observation::delayStatus)
                .max(Comparator.comparingInt(DELAYS::indexOf)).orElse(Delay.snapshot);
        return new Value(net,covered,portfolio.positions().size(),lots,freshness,List.copyOf(observations),gaps);
    }

    private String value(Position row) {
        var currency=row.currency();
        var base=portfolio.baseCurrency();
        var rate=ONE;
        if (!currency.equals(base)) {
            var fx=rates.get(currency);
            if (fx==null) return "missing_fx";
            observe(fx.from()+"/"+fx.to(),fx.tick());
            if (fx.tick().delayStatus()==Delay.stale) return "stale_fx";
            rate=fx.from().equals(currency) ? fx.rate() : ONE.divide(fx.rate(),DECIMAL128);
            rate=adjust(currency,Factor.fx,rate,base);
            check(rate.signum()>0,"invalid_fx");
        }
        if (row.kind()!=Kind.security) {
            boolean cash=row.kind()==Kind.cash;
            var amount=cash ? adjust(currency,Factor.cash,row.cash(),currency) : row.cash().negate();
            check(!cash || amount.signum()>=0,"negative_cash");
            lots.add(new Lot(null,cash ? "CASH" : "LIABILITY",currency,amount.multiply(rate)));
            return null;
        }

        var quote=quotes.get(row.instrument());
        if (quote==null) return "missing_quote";
        String group=marketGroup(row.market());
        observe(group,quote.tick());
        if (quote.tick().delayStatus()==Delay.stale) return "stale_quote";
        if (!quote.currency().equals(currency)) return "currency_mismatch";
        var shares=row.quantity();
        var cash=ZERO;
        var basis=row.corporateActionBasis();
        for (var action:actions.getOrDefault(row.instrument(),List.of())) {
            if (!action.effectiveAt().isAfter(basis)) continue;
            if (!action.effectiveAt().isAfter(portfolio.asOf())) return "inconsistent_action_basis";
            if (!currency.equals(action.currency())) return "action_currency_mismatch";
            cash=cash.add(shares.multiply(action.cashPerShare()));
            shares=shares.multiply(action.splitRatio());
            basis=action.effectiveAt();
        }
        if (!basis.equals(quote.corporateActionBasis())) return "action_basis_mismatch";
        var price=adjust(row.market(),Factor.price,quote.price(),currency);
        check(price.signum()>=0,"negative_price");
        shares=adjust(row.market(),Factor.quantity,shares,"share");
        var amount=shares.multiply(price).multiply(quote.multiplier()).multiply(rate);
        lots.add(new Lot(row.instrument(),group,currency,amount));
        if (cash.signum()!=0) lots.add(new Lot(null,"CASH",currency,cash.multiply(rate)));
        return null;
    }

    private BigDecimal adjust(String ref,Factor factor,BigDecimal original,String unit) {
        var key=new Target(ref,factor);
        var shock=shocks.get(key);
        if (shock==null) return original;
        boolean first=used.add(key);
        if (shock.change()==Change.absolute) {
            check(unit.equals(shock.unit()),"unit_mismatch");
            check(first || factor==Factor.fx,"ambiguous_absolute");
        }
        return shock.adjust(original);
    }

    private void observe(String group,Tick tick) {
        observations.add(new Observation(group,tick.observedAt(),tick.receivedAt(),tick.zone(),
                SESSIONS.contains(tick.session()) ? tick.session() : "unknown",tick.delayStatus()));
    }

    // Unrecognized or user-defined venue codes must not become labels on an otherwise safe projection.
    static String marketGroup(String market) {
        return switch (market) {
            case "XSHG","XSHE","XBEI","XHKG","XNYS","XNAS","ARCX","XASE","BATS" -> market;
            default -> "OTHER";
        };
    }

    static void requireNewObservations(Portfolio portfolio,Market original,Market replacement) {
        var before=new PortfolioValuation(portfolio,original,Map.of());
        var after=new PortfolioValuation(portfolio,replacement,Map.of());
        // A later quote cannot silently roll back the last split or omit an already accounted-for dividend.
        for (var entry:before.actions.entrySet()) {
            var latest=after.actions.getOrDefault(entry.getKey(),List.of());
            for (var event:entry.getValue()) {
                if (!event.effectiveAt().isAfter(portfolio.asOf())) continue;
                check(latest.stream().anyMatch(a->a.effectiveAt().equals(event.effectiveAt())
                        && a.currency().equals(event.currency()) && a.splitRatio().compareTo(event.splitRatio())==0
                        && a.cashPerShare().compareTo(event.cashPerShare())==0),"action_regression");
            }
        }
        boolean newer=false;
        for (var row:portfolio.positions()) {
            if (row.kind()==Kind.security) {
                var quote=after.quotes.get(row.instrument());
                var previous=before.quotes.get(row.instrument());
                if (previous==null) newer=true;
                else {
                    int order=quote.tick().observedAt().compareTo(previous.tick().observedAt());
                    check(quote.multiplier().compareTo(previous.multiplier())==0,"multiplier_changed");
                    check(order>0 || order==0 && quote.price().compareTo(previous.price())==0
                            && quote.corporateActionBasis().equals(previous.corporateActionBasis()),"quote_regression");
                    newer|=order>0;
                }
            }
            if (!row.currency().equals(portfolio.baseCurrency())) {
                var fx=after.rates.get(row.currency());
                var previous=before.rates.get(row.currency());
                if (previous==null) newer=true;
                else {
                    int order=fx.tick().observedAt().compareTo(previous.tick().observedAt());
                    check(order>0 || order==0 && fx.from().equals(previous.from())
                            && fx.rate().compareTo(previous.rate())==0,"fx_regression");
                    newer|=order>0;
                }
            }
        }
        check(newer,"market_not_newer");
    }
}
