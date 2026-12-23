package com.linkmind.finance.data.evidence;

import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.InformationTime;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Internal normalized observation. Value is already in single units, never multiply by scale again. */
public record Fact(FactRef ref, Subject subject, String market, String metric, String taxonomy, String taxonomyVersion,
                   String scope, String attribution, String comparabilityId, Map<String,String> dimensions,
                   Period period, String raw, String value, String text, String unit, String currency, String scale,
                   String sign, Integer decimals, List<FactRef> conversions, InformationTime time, Provenance evidence,
                   Quality quality, UUID rightsRef, long rightsVersion, Instant expiresAt, Long costMicros,
                   List<FactRef> conflicts, List<FactRef> checks) {
    public record Period(LocalDate start, LocalDate end, String basis, Integer fiscalYear, Integer weeks,
                         LocalDate tradingDay, String session, String zone, Instant observedAt, Instant effectiveAt) {
        public Period {
            ZoneId.of(zone);
            if (end == null || start != null && start.isAfter(end) || weeks != null && (weeks < 1 || weeks > 53)
                    || basis == null || basis.isBlank() || Set.of("ytd","annual","quarter","duration").contains(basis) && start == null
                    || "instant".equals(basis) && start != null || tradingDay != null && (session == null || observedAt == null))
                throw new IllegalArgumentException("invalid_economic_period");
        }
    }
    public record Provenance(String sourceFamily, String externalDocId, String sourceVersion, String locator,
                             String excerpt, String fingerprint, String extractorVersion, String receiptPath) {
        public Provenance {
            for (String s : List.of(sourceFamily, externalDocId, sourceVersion, locator, extractorVersion))
                if (s.isBlank() || s.length() > 1024) throw new IllegalArgumentException("missing_provenance");
        }
        @Override public String toString() { return "Provenance[restricted]"; }
    }
    public Fact {
        dimensions = Map.copyOf(dimensions);
        conversions = List.copyOf(conversions);
        conflicts = List.copyOf(conflicts);
        checks = List.copyOf(checks);
        for (String s : List.of(market, metric, taxonomy, taxonomyVersion, scope, attribution, unit, currency, sign))
            if (s.isBlank() || s.length() > 128) throw new IllegalArgumentException("invalid_measure");
        if (ref == null || subject == null || period == null || time == null || evidence == null || quality == null
                || rightsRef == null || rightsVersion < 1 || expiresAt == null || costMicros != null && costMicros < 0
                || decimals != null && Math.abs((long) decimals) > 38 || decimal(scale).signum() <= 0
                || !"N/A".equals(currency) && !currency.matches("[A-Z]{3}"))
            throw new IllegalArgumentException("invalid_fact");
        if (quality.presence() == Quality.Presence.AVAILABLE
                ? (value == null) == (text == null) || raw == null || raw.isBlank() : value != null || text != null)
            throw new IllegalArgumentException("value_presence_mismatch");
        if (value != null) decimal(value);
    }
    public static BigDecimal decimal(String s) {
        if (s == null || s.length() > 64 || !s.matches("-?(0|[1-9][0-9]*)([.][0-9]{1,24})?"))
            throw new IllegalArgumentException("decimal_required");
        var n = new BigDecimal(s);
        if (n.precision() > 38) throw new IllegalArgumentException("decimal_too_large");
        return n;
    }
    @Override public String toString() { return "Fact[" + quality.presence() + "]"; }
}
