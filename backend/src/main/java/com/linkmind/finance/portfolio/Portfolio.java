package com.linkmind.finance.portfolio;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;

/** Confirmed custody rows. All numbers are in base units, never lots, minor currency units or percentages. */
public record Portfolio(UUID portfolioVersion, Instant asOf, String baseCurrency, List<Position> positions,
                        List<PortfolioPerformance.Entry> ledger, List<PortfolioExposure.Fund> funds) {
    /** Public venue labels used for broad scenarios and projections. Preserve other identifiers only in custody. */
    public static final Map<String,String> VENUES=Map.of("XHKG","港股","XSHG","沪市","XSHE","深市","XBEI","北交所",
            "XNYS","纽交所","XNAS","纳斯达克","ARCX","NYSE Arca","XASE","NYSE American","BATS","Cboe BZX");

    public enum Kind { security, cash, liability }
    public enum Delay { realtime, delayed, unknown, snapshot, stale, suspended, closed }

    public Portfolio(UUID portfolioVersion,Instant asOf,String baseCurrency,List<Position> positions) {
        this(portfolioVersion,asOf,baseCurrency,positions,List.of(),List.of());
    }

    public Portfolio {
        check(portfolioVersion!=null && asOf!=null,"invalid_portfolio");
        requireCurrency(baseCurrency);
        positions=List.copyOf(positions);
        check(!positions.isEmpty() && positions.size()<=10000,"position_count");
        ledger=ledger==null ? List.of() : List.copyOf(ledger);
        funds=funds==null ? List.of() : List.copyOf(funds);
        check(ledger.size()<=10000 && funds.size()<=positions.size(),"portfolio_size");
        var flows=new HashSet<PortfolioPerformance.Entry>();
        for (var flow:ledger) {
            check(!flow.at().isAfter(asOf) && (flow.fx()==null || !flow.fx().tick().receivedAt().isAfter(asOf)),
                    "future_flow");
            check(flows.add(flow),"duplicate_flow");
            if (flow.fx()!=null) {
                var fx=flow.fx();
                check(!flow.currency().equals(baseCurrency)
                        && Set.of(fx.from(),fx.to()).equals(Set.of(flow.currency(),baseCurrency)),"flow_fx_mismatch");
            }
        }
        var seen=new HashSet<UUID>();
        var held=new HashMap<UUID,Position>();
        for (var row:positions) {
            check(seen.add(row.positionId),"duplicate_position");
            if (row.instrument!=null) {
                var prior=held.putIfAbsent(row.instrument,row);
                check(prior==null || prior.market.equals(row.market) && prior.currency.equals(row.currency)
                        && prior.corporateActionBasis.equals(row.corporateActionBasis),"inconsistent_listing");
            }
            check(row.corporateActionBasis==null || !row.corporateActionBasis.isAfter(asOf),"future_basis");
        }
        int partCount=0;
        for (var fund:funds) {
            check(!fund.asOf().isAfter(asOf) && held.remove(fund.instrument())!=null,"invalid_fund");
            partCount+=fund.parts().size();
            check(partCount<=50000,"fund_size");
        }
    }

    /** Combine trusted counter views in the caller's valuation order. Ordinary imports reject repeats. */
    public static Portfolio fromCustodyViews(UUID version,Instant asOf,String currency,List<Position> rows,
                                             Map<UUID,UUID> securityByListing) {
        check(rows.size()<=10000,"position_count");
        var lots=new LinkedHashMap<UUID,Position>();
        for (var row:rows) {
            var first=lots.putIfAbsent(row.positionId,row);
            if (first==null) continue;
            check(first.kind==Kind.security && row.kind==Kind.security && !first.instrument.equals(row.instrument)
                    && securityByListing.get(row.instrument)!=null
                    && securityByListing.get(row.instrument).equals(securityByListing.get(first.instrument))
                    && first.quantity.compareTo(row.quantity)==0
                    && first.corporateActionBasis.equals(row.corporateActionBasis),"conflicting_custody");
        }
        return new Portfolio(version,asOf,currency,List.copyOf(lots.values()));
    }

    /** positionId identifies a custody lot, not an instrument. Quantity carries the short sign. */
    public record Position(UUID positionId, Kind kind, UUID instrument, String market, BigDecimal quantity,
                           BigDecimal cash, String currency, Instant corporateActionBasis, BigDecimal cost) {
        public Position {
            check(positionId!=null && kind!=null,"invalid_position");
            requireCurrency(currency);
            if (kind==Kind.security) {
                check(instrument!=null && market!=null && market.matches("[A-Z0-9]{4}") && corporateActionBasis!=null
                        && cash==null && number(quantity).signum()!=0,"invalid_security");
                check(cost==null || number(cost).signum()>=0,"invalid_cost");
            } else {
                check(instrument==null && market==null && quantity==null && corporateActionBasis==null
                        && cost==null && number(cash).signum()>=0,"invalid_cash");
            }
        }

        @Override public String toString() { return "Position[private]"; }
    }

    public record Tick(String source, Instant observedAt, Instant receivedAt, String zone, String session,
                       Delay delayStatus) {
        public Tick {
            check(source!=null && !source.isBlank() && source.length()<=120 && zone!=null && zone.length()<=64
                    && observedAt!=null && receivedAt!=null && !observedAt.isAfter(receivedAt)
                    && session!=null && !session.isBlank() && session.length()<=32 && delayStatus!=null,"invalid_tick");
            try { ZoneId.of(zone); }
            catch (java.time.DateTimeException invalid) { throw new IllegalArgumentException("invalid_zone"); }
        }

        @Override public String toString() { return "Tick[private]"; }
    }

    /** Unadjusted price. The basis is the last included action, or the same anchor as the custody row. */
    public record Quote(UUID instrument, String currency, BigDecimal price, BigDecimal multiplier,
                        Instant corporateActionBasis, Tick tick) {
        public Quote {
            requireCurrency(currency);
            check(instrument!=null && number(price).signum()>=0 && number(multiplier).signum()>0 && tick!=null
                    && corporateActionBasis!=null && !corporateActionBasis.isAfter(tick.observedAt),"invalid_quote");
        }

        @Override public String toString() { return "Quote[private]"; }
    }

    /** One unit of from buys rate units of to. */
    public record Fx(String from, String to, BigDecimal rate, Tick tick) {
        public Fx {
            requireCurrency(from);
            requireCurrency(to);
            check(!from.equals(to) && number(rate).signum()>0 && tick!=null,"invalid_fx");
        }

        @Override public String toString() { return "Fx[private]"; }
    }

    /** Cash per old share, followed by the split. A cash distribution retained inside the portfolio is internal. */
    public record Action(UUID instrument, Instant effectiveAt, BigDecimal splitRatio, BigDecimal cashPerShare,
                         String currency, Tick tick) {
        public Action {
            requireCurrency(currency);
            check(instrument!=null && effectiveAt!=null && tick!=null && number(splitRatio).signum()>0
                    && number(cashPerShare).signum()>=0,"invalid_action");
        }

        @Override public String toString() { return "Action[private]"; }
    }

    public record Market(Instant asOf, List<Quote> quotes, List<Fx> fx, List<Action> actions) {
        public Market {
            quotes=List.copyOf(quotes);
            fx=List.copyOf(fx);
            actions=List.copyOf(actions);
            check(asOf!=null && quotes.size()<=10000 && fx.size()<=512 && actions.size()<=10000,"market_size");
            var instruments=new HashSet<UUID>();
            var pairs=new HashSet<Set<String>>();
            var events=new HashMap<UUID,Set<Instant>>();
            for (var quote:quotes) {
                check(!quote.tick.receivedAt.isAfter(asOf),"future_quote");
                check(instruments.add(quote.instrument),"duplicate_quote");
            }
            for (var rate:fx) {
                check(!rate.tick.receivedAt.isAfter(asOf),"future_fx");
                check(pairs.add(Set.of(rate.from,rate.to)),"duplicate_fx");
            }
            for (var action:actions) {
                check(!action.tick.receivedAt.isAfter(asOf),"future_action");
                var dates=events.computeIfAbsent(action.instrument,id->new HashSet<>());
                check(dates.add(action.effectiveAt) && dates.size()<=128,"conflicting_actions");
            }
        }

        @Override public String toString() { return "Market[private]"; }
    }

    static BigDecimal number(BigDecimal value) {
        check(value!=null && value.precision()<=38 && Math.abs((long)value.scale())<=24,"invalid_decimal");
        return value;
    }

    static void requireCurrency(String currency) {
        check(currency!=null && currency.matches("[A-Z]{3}") && !currency.equals("XXX"),"invalid_currency");
        try { Currency.getInstance(currency); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("invalid_currency"); }
    }

    static void check(boolean condition,String code) {
        if (!condition) throw new IllegalArgumentException(code);
    }

    @Override public String toString() { return "Portfolio[private]"; }
}
