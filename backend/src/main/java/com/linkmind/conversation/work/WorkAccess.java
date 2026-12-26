package com.linkmind.conversation.work;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Work visibility, dispatch grants and assistant lifecycle transitions. */
public interface WorkAccess {
    String entry(UUID id);
    Optional<Item> worker(UUID id);
    Optional<UUID> origin(UUID turn, int step);
    List<UUID> liveTurns(UUID id);

    boolean authorized(UUID id, long version);
    boolean currentTrigger(UUID turn);
    boolean missedTrigger(UUID turn);
    boolean pendingOrigin(UUID origin);
    void suspend(String owner);
    void renew(String owner, long generation);
    List<UUID> lockWorkers(String owner, UUID conversation);
    void retire(String owner, UUID conversation);

    record Item(UUID id, UUID mainId, UUID workerId, String title, String goal, long grantVersion, long version,
                String state, String question, String eventKey, UUID lastTurnId, String pausedFrom, String provider, String model,
                String turnState, String reason, UUID activeTurnId, String reasoningEffort, OffsetDateTime wakeAt,
                Long scheduleRevision, Integer dayMask, String localTime, String zone, OffsetDateTime nextAt,
                UUID originConversationId, long originGrantVersion, String originRevision, long assistantGeneration,
                String destinationKind, UUID scopeGrantId, Long scopeGrantRevision, UUID originMessageId, boolean observation,
                String calendar, boolean triggerPaused) {
        public boolean ownerWeb() { return "OWNER_WEB".equals(destinationKind); }
        boolean recurring() { return scheduleRevision != null; }
        Optional<WorkSchedule.Saved> schedule() {
            return recurring() ? Optional.of(new WorkSchedule.Saved(scheduleRevision,
                    WorkSchedule.stored(dayMask,localTime,zone,calendar),nextAt,triggerPaused))
                    : Optional.empty();
        }
        public boolean closed() { return state.equals("WITHDRAWN") || state.equals("COMPLETED"); }
    }
}
