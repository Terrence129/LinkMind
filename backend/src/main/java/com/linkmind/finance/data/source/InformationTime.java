package com.linkmind.finance.data.source;

import java.time.*;
import java.util.Optional;

/** A date-only release becomes usable at the next local midnight, including DST transitions. */
public record InformationTime(Instant publishedAt, LocalDate publishedOn, String zone, Instant sourceAvailableAt,
                              Instant receivedAt, Instant validatedAt, boolean privateImport, Instant confirmedAt) {
    public InformationTime {
        ZoneId.of(zone);
        if (publishedAt != null && publishedOn != null || validatedAt.isBefore(receivedAt)
                || confirmedAt != null && confirmedAt.isBefore(receivedAt) || !privateImport && confirmedAt != null)
            throw new IllegalArgumentException("invalid_information_time");
    }
    public Optional<Instant> knownAt(KnowledgeView view) {
        if (privateImport) return view != KnowledgeView.SYSTEM || confirmedAt == null
                ? Optional.empty() : Optional.of(later(confirmedAt, validatedAt));
        var release = publishedOn != null ? publishedOn.plusDays(1).atStartOfDay(ZoneId.of(zone)).toInstant() : publishedAt;
        if (release == null) return Optional.empty();
        return switch (view) {
            case PUBLIC -> Optional.of(release);
            case PROVIDER -> Optional.ofNullable(sourceAvailableAt).map(t -> later(release, t));
            case SYSTEM -> Optional.of(later(release, validatedAt));
        };
    }
    public boolean visible(Instant asOf, KnowledgeView view) {
        return knownAt(view).filter(t -> !t.isAfter(asOf)).isPresent();
    }
    private static Instant later(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
}
