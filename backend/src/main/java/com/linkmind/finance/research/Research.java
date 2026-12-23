package com.linkmind.finance.research;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Internal references only. The owner and the authority to read a revision travel separately. */
public record Research(UUID id, int headRev) {
    public Research {
        Objects.requireNonNull(id);
        if (headRev < 1) throw new IllegalArgumentException("headRev");
    }

    public Rev head() { return new Rev(id, headRev); }

    public record Rev(UUID researchId, int rev) {
        public Rev {
            Objects.requireNonNull(researchId);
            if (rev < 1) throw new IllegalArgumentException("rev");
        }
    }

    /** Immutable business payload for a result binding. No text, prices, private handles or grants. */
    public record Result(Rev revision, List<UUID> claimIds) {
        public static final String PROVIDER = "research";

        public Result {
            Objects.requireNonNull(revision);
            claimIds = List.copyOf(claimIds);
            if (claimIds.isEmpty() || claimIds.size() > 64 || claimIds.stream().distinct().count() != claimIds.size())
                throw new IllegalArgumentException("claimIds");
        }
    }

    public enum Kind { fact, statement, derived, inference, hypothesis, unknown }
    public enum Author { user, assistant, system }
    public enum Role { support, challenge, gap, input }
    public enum State { untested, supported, challenged, refuted, pending, insufficient, superseded }

    public record Change(UUID researchId, int rev, String state, List<UUID> changedClaimIds) {
        public Change {
            new Rev(researchId, rev);
            changedClaimIds = List.copyOf(changedClaimIds);
        }
    }
}
