package com.linkmind.finance.data.source;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Internal dispatch context. Always compare with current rights before dispatch and delivery. */
public record Access(String owner, UUID rightsRef, long rightsVersion, String sourceFamily, Protocol protocol,
                     Purpose purpose, String destination, String market, String dataset, String region,
                     UUID operationId, Instant expiresAt, Budget budget) {
    public static final String OWNER_WEB = "OWNER_WEB";
    public enum Protocol { LOCAL, REST, MCP }
    public enum Purpose {
        READ, DISPLAY, CALCULATE, RETAIN, RETAIN_RAW, RETAIN_DERIVED, RETAIN_IDENTIFIER, RETAIN_DIGEST,
        REPLAY, OBSERVE, MODEL, EXPORT, SHARE, SEND_IDENTIFIER
    }
    public record Budget(Instant deadline, int requests, int bytes, int concurrency, int tokens, long costMicros) {
        public Budget {
            if (deadline == null || requests < 0 || bytes <= 0 || concurrency < 1 || tokens < 0 || costMicros < 0)
                throw new IllegalArgumentException("invalid_budget");
        }
    }
    public Access {
        for (String s : List.of(owner, sourceFamily, destination, market, dataset, region))
            if (s.isBlank()) throw new IllegalArgumentException("invalid_access");
        if (rightsRef == null || rightsVersion < 1 || protocol == null || purpose == null
                || operationId == null || expiresAt == null || budget == null)
            throw new IllegalArgumentException("invalid_access");
    }
}
