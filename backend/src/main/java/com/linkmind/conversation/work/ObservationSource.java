package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.Fact;

import java.time.*;
import java.util.*;

/** Local evidence only. Reading a page must never start network, model or portfolio work. */
interface ObservationSource {
    record Target(String targetRef, String label, String unit, String coverage, Instant expiresAt) {}
    record Authorized(Target target, UUID rightsRef, long rightsVersion, boolean history) {}
    record Change(String logicalEvent, String revision, boolean correction, Fact fact) {}
    record Page(List<Change> changes, boolean complete) {}

    List<Authorized> catalog(String owner, UUID conversation, String modelProvider);
    Page changes(String owner, UUID conversation, Authorized selection, Instant after, Instant through);
}
