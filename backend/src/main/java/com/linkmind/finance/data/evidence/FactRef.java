package com.linkmind.finance.data.evidence;

import java.util.UUID;

/** Scoped to one owner. A reference never authorizes a read. */
public record FactRef(UUID documentId, int rev, String factKey, String mappingVersion) {
    public FactRef {
        if (documentId == null || rev < 1 || factKey == null || factKey.isBlank() || factKey.length() > 512
                || mappingVersion == null || mappingVersion.isBlank() || mappingVersion.length() > 96)
            throw new IllegalArgumentException("invalid_fact_ref");
    }
}
