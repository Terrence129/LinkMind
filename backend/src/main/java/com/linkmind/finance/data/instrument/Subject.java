package com.linkmind.finance.data.instrument;

import java.time.LocalDate;
import java.util.UUID;

/** Economic identity at a venue date. A listing never stands for an issuer's entire share capital. */
public record Subject(UUID issuerId, UUID securityId, UUID listingId, String counter, LocalDate effectiveOn) {
    public Subject {
        if (issuerId == null || effectiveOn == null || listingId != null && securityId == null
                || counter != null && (listingId == null || counter.isBlank() || counter.length() > 32))
            throw new IllegalArgumentException("invalid_subject");
    }
}
