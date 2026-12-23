package com.linkmind.finance.data.evidence;

import java.math.BigDecimal;
import java.util.*;

/** Independent mirrors do not vote. A restatement only invalidates the explicitly linked original. */
public final class EvidenceComparison {
    private EvidenceComparison() {}

    public static boolean comparable(Fact a, Fact b) {
        return a.subject().issuerId().equals(b.subject().issuerId())
                && Objects.equals(a.subject().securityId(),b.subject().securityId())
                && Objects.equals(a.subject().listingId(),b.subject().listingId())
                && Objects.equals(a.subject().counter(),b.subject().counter())
                && a.metric().equals(b.metric()) && a.taxonomy().equals(b.taxonomy())
                && a.taxonomyVersion().equals(b.taxonomyVersion()) && a.scope().equals(b.scope())
                && a.attribution().equals(b.attribution()) && a.dimensions().equals(b.dimensions())
                && a.unit().equals(b.unit()) && a.currency().equals(b.currency()) && a.sign().equals(b.sign())
                && a.comparabilityId()!=null && !a.comparabilityId().isBlank()
                && a.comparabilityId().equals(b.comparabilityId());
    }

    static List<Fact> reconcile(List<Fact> input) {
        var rows = new ArrayList<Fact>();
        var seen = new HashSet<List<?>>();
        for (var f : input) {
            var e = f.evidence();
            var identity = e.fingerprint()==null ? List.of(e.sourceFamily(),e.externalDocId(),e.sourceVersion())
                    : List.of(e.fingerprint());
            if (seen.add(Arrays.asList(identity,e.locator(),f.subject(),f.metric(),f.period(),f.dimensions(),
                    f.ref().mappingVersion(),f.value(),f.text(),f.unit(),f.currency(),f.scope(),f.attribution(),
                    f.taxonomy(),f.taxonomyVersion(),f.comparabilityId(),f.sign(),f.decimals()))) rows.add(f);
        }
        return rows.stream().map(f -> {
            var conflicts = new ArrayList<FactRef>();
            var checks = new ArrayList<FactRef>();
            for (var other : rows) {
                if (f==other || !f.period().equals(other.period()) || f.value()==null || other.value()==null
                        || !comparable(f,other)) continue;
                BigDecimal delta = Fact.decimal(f.value()).subtract(Fact.decimal(other.value())).abs();
                if (delta.compareTo(tolerance(f).add(tolerance(other)))>0) conflicts.add(other.ref());
                else if (independent(f.evidence(),other.evidence())) checks.add(other.ref());
            }
            if (conflicts.isEmpty() && checks.isEmpty()) return f;
            return new Fact(f.ref(),f.subject(),f.market(),f.metric(),f.taxonomy(),f.taxonomyVersion(),
                    f.scope(),f.attribution(),f.comparabilityId(),f.dimensions(),f.period(),f.raw(),f.value(),f.text(),
                    f.unit(),f.currency(),f.scale(),f.sign(),f.decimals(),f.conversions(),f.time(),f.evidence(),
                    conflicts.isEmpty()?f.quality():f.quality().with(Quality.Flag.CONFLICT,"conflicting_releases"),
                    f.rightsRef(),f.rightsVersion(),f.expiresAt(),f.costMicros(),conflicts,checks);
        }).toList();
    }

    private static boolean independent(Fact.Provenance a,Fact.Provenance b) {
        if (a.sourceFamily().equals(b.sourceFamily())) return false;
        if (a.fingerprint()!=null && a.fingerprint().equals(b.fingerprint())) return false;
        return !a.externalDocId().equals(b.externalDocId()) || !a.sourceVersion().equals(b.sourceVersion());
    }

    private static BigDecimal tolerance(Fact f) {
        return f.decimals()==null ? BigDecimal.ZERO : new BigDecimal("0.5").scaleByPowerOfTen(-f.decimals());
    }
}
