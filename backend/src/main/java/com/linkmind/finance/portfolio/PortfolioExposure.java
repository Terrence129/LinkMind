package com.linkmind.finance.portfolio;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static com.linkmind.finance.portfolio.Portfolio.check;
import static com.linkmind.finance.portfolio.Portfolio.number;
import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;

/** Internal, authorized exposure breakdown. Reference labels and issuer IDs are not hidden projection fields. */
public final class PortfolioExposure {
    private PortfolioExposure() {}

    public enum Dimension { issuer, currency, industry, geography, factor }
    public record Classification(UUID issuer, String currency, String industry, String geography, String factor) {
        public Classification {
            if (currency!=null) Portfolio.requireCurrency(currency);
        }
        @Override public String toString() { return "Classification[private]"; }
    }

    public record Part(UUID instrument, BigDecimal weight) {
        public Part {
            check(instrument!=null && number(weight).signum()>0 && weight.compareTo(ONE)<=0,"invalid_fund_part");
        }
        @Override public String toString() { return "Part[private]"; }
    }

    /** One disclosed fund layer only. Missing weight remains unknown; a leveraged fund needs a different model. */
    public record Fund(UUID instrument, Instant asOf, List<Part> parts) {
        public Fund {
            parts=List.copyOf(parts);
            check(instrument!=null && asOf!=null && parts.size()<=10000,"invalid_fund");
            var seen=new HashSet<UUID>();
            var total=ZERO;
            for (var part:parts) {
                check(!part.instrument.equals(instrument) && seen.add(part.instrument),"duplicate_fund_part");
                total=total.add(part.weight);
            }
            check(total.compareTo(ONE)<=0,"excess_fund_weight");
        }
        @Override public String toString() { return "Fund[private]"; }
    }

    public record Breakdown(Map<String,String> weights, Map<UUID,Instant> disclosures, Set<String> gaps) {
        public Breakdown {
            weights=Map.copyOf(weights);
            disclosures=Map.copyOf(disclosures);
            gaps=Set.copyOf(gaps);
        }
        @Override public String toString() { return "Breakdown[private]"; }
    }

    public static Breakdown analyze(PortfolioScenario scenario,Dimension dimension,
                                    Map<UUID,Classification> byInstrument) {
        var value=scenario.value();
        if (!value.positive()) return new Breakdown(Map.of(),Map.of(),
                value.net()==null ? value.gaps() : Set.of("nonpositive_nav"));
        var funds=new HashMap<UUID,Fund>();
        var dates=new HashMap<UUID,Instant>();
        for (var fund:scenario.portfolio().funds()) {
            funds.put(fund.instrument,fund);
            dates.put(fund.instrument,fund.asOf);
        }
        var amounts=new TreeMap<String,BigDecimal>();
        var fundTotals=new HashMap<UUID,BigDecimal>();
        for (var lot:value.lots()) {
            if (funds.containsKey(lot.instrument())) {
                fundTotals.merge(lot.instrument(),lot.amount(),BigDecimal::add);
                continue;
            }
            var group=dimension==Dimension.currency ? lot.currency() : lot.instrument()==null ? lot.group()
                    : key(dimension,byInstrument.get(lot.instrument()));
            amounts.merge(group,lot.amount(),BigDecimal::add);
        }
        fundTotals.forEach((id,total)->{
            var rest=total;
            for (var part:funds.get(id).parts) {
                var contribution=total.multiply(part.weight);
                rest=rest.subtract(contribution);
                amounts.merge(key(dimension,byInstrument.get(part.instrument)),contribution,BigDecimal::add);
            }
            if (rest.signum()!=0) amounts.merge("UNKNOWN",rest,BigDecimal::add);
        });
        var weights=new TreeMap<String,String>();
        amounts.forEach((key,amount)->weights.put(key,PortfolioScenario.rate(amount,value.net())));
        return new Breakdown(weights,dates,weights.containsKey("UNKNOWN") ? Set.of("partial_exposure") : Set.of());
    }

    private static String key(Dimension dimension,Classification classification) {
        if (classification==null) return "UNKNOWN";
        String code=switch (dimension) {
            case issuer -> Objects.toString(classification.issuer,null);
            case currency -> classification.currency;
            case industry -> classification.industry;
            case geography -> classification.geography;
            case factor -> classification.factor;
        };
        return code==null || code.isBlank() ? "UNKNOWN" : code;
    }
}
