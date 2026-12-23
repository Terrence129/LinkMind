package com.linkmind.conversation.result;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Registered by trusted business code. No network or model calls inside the result transaction. */
public interface ResultProvider {
    String name();

    record ResultRef(String owner, UUID conversationId, UUID resultId, int rev, UUID privacyRef) {}

    /** Re-evaluate sources, retention and privacy for this precise purpose. Empty means invisible.
     * For a sharePreview also resolve and authorize the destination. A null device never grants reveal.
     * A write must hold the relevant resource locks through commit. */
    record ReaderContext(String purpose, UUID destinationRef, String device, boolean write) {}
    record Access(UUID baseRef, String status, long privacyEpoch, String rightsEpoch,
                  OffsetDateTime expiresAt, boolean hidden) {}
    Optional<Access> access(ResultRef ref, ReaderContext reader);

    /** Explicit opt-in for retaining the exact audience preview in an owner-reviewed notice and
     * delivering it unchanged to that audience. Check the independent source SHARE and retention
     * grants for this route, including group scope. The default excludes all private/local inputs.
     * A granted preview, display or export is insufficient. No dispatch or authorization minting. */
    default Optional<Access> deliveryAccess(ResultRef ref, ReaderContext reader) {
        return Optional.empty();
    }

    /** Construct a fresh allowlisted projection from the immutable business revision. */
    Projection project(ResultRef ref, ReaderContext reader, ResultLink link);

    default Optional<Projection.Detail> evidence(ResultRef ref, ReaderContext reader, String item) {
        return Optional.empty();
    }

    default Projection preview(ResultRef ref, Map<String, String> inputs, ReaderContext reader, ResultLink link) {
        throw new UnsupportedOperationException();
    }

    /** Persist a new immutable revision in this transaction for apply/end/refresh. Hide and reveal
     * change only shared policy and a short-lived login grant. Research actions do not move the base.
     * For refresh the provider resolves its independently recorded receipt by commandId. With keep,
     * expose the authorized comparison on the next project() without moving the scenario base. */
    default void execute(ResultRef ref, Command command, ReaderContext reader) {
        throw new UnsupportedOperationException();
    }

    /** Local evidence only. A recovered POST may finish a refresh only after a durable receipt
     * proves dispatch succeeded for this exact command. Never retry the network request here. */
    default Optional<Command> confirmedRefresh(ResultRef ref, UUID commandId, ReaderContext reader) {
        return Optional.empty();
    }

    /** Called once outside the transaction after registration and final preflight. Record the actual
     * upstream outcome separately. No head changes here. Unknown outcomes must never be redispatched. */
    default void refresh(ResultRef ref, Command command, ReaderContext reader) {
        throw new UnsupportedOperationException();
    }
}
