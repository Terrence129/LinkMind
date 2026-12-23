package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.Fact;

import java.time.*;
import java.util.*;

/** Local evidence only. Reading a page must never start network, model or portfolio work. */
interface ObservationSource {
    record Target(String targetRef, String label, String unit, String coverage, Instant expiresAt) {}
    record Grant(UUID id, long version) {}
    record Authorized(Target target, UUID rightsRef, long rightsVersion, boolean history, Set<Grant> grants) {
        boolean accepts(UUID id, long version) { return grants.contains(new Grant(id,version)); }
    }
    record Change(String logicalEvent, String revision, boolean correction, Fact fact) {}
    record Page(List<Change> changes, boolean complete) {}

    List<Authorized> catalog(String owner, UUID conversation, String modelProvider);
    boolean retained(String owner, UUID work);
    Page changes(String owner, UUID conversation, Authorized selection, Instant after, Instant through);
}
