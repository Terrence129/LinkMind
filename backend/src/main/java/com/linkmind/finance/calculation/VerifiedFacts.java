package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.Quality;
import com.linkmind.finance.data.evidence.Fact;
import java.util.*;
import java.time.temporal.ChronoUnit;

/** Request-scoped inputs resolved and authorized outside the pure evaluator. Never populated from tool JSON. */
public record VerifiedFacts(Map<FactRef, Entry> facts, Map<String, Entry> nodes) {
    public VerifiedFacts {
        facts = Map.copyOf(facts);
        nodes = Map.copyOf(nodes);
    }

    public record Entry(Operand.Quantity quantity, Quality quality) {}

    /** E has already applied the raw multiplier. Do not apply it again. */
    public static VerifiedFacts of(Collection<Fact> authorized) {
        var facts = new LinkedHashMap<FactRef,Entry>();
        var comparable = new HashMap<String,List<Object>>();
        for (var fact:authorized) {
            var p=fact.period();
            var quality=fact.quality();
            Operand.Quantity q=null;
            if (fact.value()!=null && fact.comparabilityId()!=null && p.fiscalYear()!=null) {
                String id=fact.comparabilityId();
                var dimensions=new TreeMap<>(fact.dimensions());
                String ordinal=dimensions.remove("fiscalQuarter");
                var context=List.<Object>of(fact.taxonomy(),fact.taxonomyVersion(),fact.attribution(),dimensions);
                var existing=comparable.putIfAbsent(id,context);
                if (existing!=null && !existing.equals(context)) throw new IllegalArgumentException("scope_conflict");
                if (!fact.conflicts().isEmpty()) quality=quality.with(Quality.Flag.CONFLICT,"unresolved_conflict");
                var start=p.start()==null?p.end():p.start();
                // Duration since the verified fiscal start gives an ordinal for cumulative flows.
                int quarter=switch (p.basis()) {
                    case "annual","ttm" -> 4;
                    case "ytd" -> (int)((ChronoUnit.DAYS.between(start,p.end())+46)/91);
                    case "instant" -> ordinal==null?4:Integer.parseInt(ordinal);
                    default -> ordinal==null?0:Integer.parseInt(ordinal);
                };
                if (quarter>0 && quarter<=4) {
                    var period=new Operand.Period(start,p.end(),p.fiscalYear(),quarter,p.basis());
                    var subject=fact.subject();
                    var security=subject.listingId()!=null?subject.listingId():subject.securityId();
                    q=new Operand.Quantity(fact.value(),fact.unit(),"N/A".equals(fact.currency())?null:fact.currency(),
                            1,period,fact.metric(),(security==null?subject.issuerId():security).toString(),fact.scope(),id);
                }
            }
            if (facts.put(fact.ref(),new Entry(q,quality))!=null) throw new IllegalArgumentException("duplicate_fact");
        }
        return new VerifiedFacts(facts,Map.of());
    }

    public static VerifiedFacts empty() { return new VerifiedFacts(Map.of(), Map.of()); }
}
