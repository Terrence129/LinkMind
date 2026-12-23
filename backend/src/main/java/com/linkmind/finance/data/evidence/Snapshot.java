package com.linkmind.finance.data.evidence;

import com.linkmind.finance.data.source.KnowledgeView;
import java.time.Instant;
import java.util.*;

public record Snapshot(UUID id, UUID portfolioVersion, Instant asOf, KnowledgeView view,
                       List<FactRef> members, List<UUID> rightsRef, Instant expiresAt) {
    public Snapshot {
        members = List.copyOf(members);
        rightsRef = List.copyOf(rightsRef);
        if (id == null || asOf == null || view == null || expiresAt == null || rightsRef.isEmpty()
                || members.isEmpty() && portfolioVersion == null || new HashSet<>(members).size() != members.size()
                || new HashSet<>(rightsRef).size() != rightsRef.size())
            throw new IllegalArgumentException("invalid_snapshot");
    }
}
