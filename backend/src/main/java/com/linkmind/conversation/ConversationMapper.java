package com.linkmind.conversation;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.WebSearch;
import com.linkmind.conversation.turn.Turn;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
public interface ConversationMapper {
    String workDisclosure(UUID conversationId);
    List<Session> listConversations(@Param("owner") String owner);

    Session insertChat(String owner, UUID id);

    void insertMainIfMissing(String owner, UUID id);

    Session findMain(@Param("owner") String owner);

    Optional<Session> findOwnedConversation(String owner, UUID id, boolean lock);

    List<Message> listMessages(@Param("conversationId") UUID conversationId);

    List<Snapshot> listTurns(@Param("conversationId") UUID conversationId);

    List<Message> listReplies(@Param("turnId") UUID turnId);

    Optional<Snapshot> findOwnedTurn(String owner, UUID turnId);

    List<Turn.ReasoningPart> listReasoning(List<UUID> conversations, UUID turnId);
    void markNativeSteer(UUID turnId, int call, Long through);
    boolean hasPendingNativeSteer(@Param("turnId") UUID turnId);
    boolean needsSteerReceipt(UUID turnId, long after, long through);
    boolean appendReasoning(UUID turnId, long cutoff, int call, String block, String text);
    int settleReasoning(UUID turnId, int call, String outcome);
    Message moveQueuedMessage(UUID id, UUID turnId, long sequence);

    List<EventRow> listEvents(UUID turnId, long after);

    Optional<ExistingMessage> findSubmittedMessage(UUID conversationId, UUID clientId);

    Optional<Snapshot> findRunning(@Param("conversationId") UUID conversationId);
    Optional<Snapshot> findScopedTurn(UUID conversationId, UUID turnId);
    void prioritizeTurn(UUID conversationId, UUID turnId);

    Optional<Snapshot> findPendingTail(@Param("conversationId") UUID conversationId);

    void updateTitle(UUID id, String title);

    void cancelUnfinishedCalls(UUID turnId, String reason);

    boolean hasQueuedTurns();
    boolean tryLockAdmission();
    Optional<UUID> lockNextQueuedConversation(Set<String> owners, int capacity);

    Optional<ClaimedTurn> claimNextTurn(UUID conversationId, UUID worker, int seconds);

    Optional<Long> renewWorker(UUID turnId, UUID worker, int seconds);
    void releaseWorker(UUID turnId, UUID worker);
    void clearOrphan(@Param("turnId") UUID turnId);
    Optional<Orphan> lockOrphan(@Param("owners") Set<String> owners);
    void truncateReplies(UUID turnId, long cursor);
    Optional<UUID> findRecovery(@Param("source") UUID source);
    Optional<UUID> findRecoveryOperation(UUID conversationId, UUID operation);
    void setRecovery(UUID turnId, UUID source);
    void saveRecoveryOperation(UUID conversationId, UUID operation, UUID source, UUID successor);
    int initializeRetention(@Param("seconds") int seconds);
    Optional<UUID> lockExpiredEvents(@Param("scope") UUID scope);
    int pruneEvents(UUID turnId, int limit);
    List<SettingsRow> readSettings(String owner, String provider, String model);
    void writeSettings(String owner, String provider, String model, String settings);
    void deleteSettings(String owner, String provider, String model);
    void recordAccounting(UUID turnId, int step, java.math.BigDecimal cost, String usage, String failure);

    List<String> searchActivity(String owner, UUID conversationId, UUID turnId, long cutoff, long version,
                                String query, int offset, int limit);

    List<UUID> recoveryCandidates(@Param("turn") UUID turn);

    List<ToolRow> recoveryTools(@Param("turn") UUID turn);

    Optional<UUID> originalWrite(UUID turn, ToolRow row);

    List<SummaryRow> listSummaries(UUID conversationId, long cutoff);
    void insertSummary(@Param("row") SummaryRow row);
    record SettingsRow(String provider, String model, String settings) {}
    record Orphan(UUID id, UUID conversationId, String state) {}
    record SummaryRow(UUID id, UUID conversationId, UUID turnId, int callSequence, String sourceIds,
                      String sourceFingerprint, long firstSequence, long lastSequence, long accessVersion, String text) {}

    long deferredExecutionSequence(@Param("turnId") UUID turnId);

    List<QueueItem> listQueue(@Param("conversations") List<UUID> conversations);

    void setDeferred(@Param("turnId") UUID turnId);

    void updateQueuePosition(UUID turnId, long position);

    void editQueuedMessage(UUID messageId, String text);

    void recordDelivery(UUID messageId, String fingerprint);

    void markSteer(UUID turnId, long sequence);

    long steerThrough(@Param("turnId") UUID turnId);

    List<UUID> listSteeredReplies(@Param("conversationId") UUID conversationId);

    long lastMessageSequence(@Param("conversationId") UUID conversationId);

    boolean inputsCurrent(UUID conversationId, UUID turnId, long cutoff, String versions, boolean prefix);

    List<Message> steerMessages(UUID conversationId, UUID turnId, long cutoff, long after);

    List<Message> listModelContext(UUID conversationId, UUID turnId, long cutoff);

    record ModelCall(UUID turnId, String purpose, long cutoff, String messageIds,
                     UUID assistantId, String toolDefinitions, String toolResultIds, String sourceIds,
                     UUID summary, Integer tokens, int decision, Integer prior, Integer delay) {}
    int insertModelCall(ModelCall call);

    List<UUID> acceptInput(UUID turnId, int call, int decision);

    @org.apache.ibatis.annotations.Select("SELECT EXISTS(SELECT FROM conversation_message WHERE id=#{id} AND text='')")
    boolean replyEmpty(UUID id);

    boolean appendMessageText(UUID turnId, long cutoff, UUID id, String text);

    void finishCall(UUID turnId, int step, String reason, boolean onlyOpen);

    default void finishCall(UUID turnId, int step, String reason) {
        finishCall(turnId, step, reason, false);
    }

    boolean hasFollowUp(UUID turnId, long cutoff);

    boolean hasUnseenInput(UUID conversationId, UUID turnId, int step);

    record TurnAccess(String entry, long cutoff, long version, boolean allowed, boolean ownerIngress,
                      boolean queued, boolean available, Long cursor) {
        public AgentTool.Scope scope(Turn turn) {
            return new AgentTool.Scope(turn, entry, version, ownerIngress, allowed, queued);
        }
    }

    TurnAccess turnAccess(Turn turn);

    ToolAccess toolAccess(@Param("conversationId") UUID conversationId);

    Optional<ToolRow> findTool(UUID turnId, String callId);

    List<ToolRow> listTools(@Param("conversations") List<UUID> conversations);

    List<ToolRow> selectedTools(UUID conversationId, Set<UUID> operations);

    List<ToolRow> listTurnTools(@Param("turnId") UUID turnId);

    boolean hasPriorEffect(UUID conversationId, ToolRow row);

    @org.apache.ibatis.annotations.MapKey("id")
    Map<UUID, Turn.Ending> listInterruptedTurns(@Param("conversationId") UUID conversationId);

    boolean ownsToolResult(UUID conversationId, UUID operationId);

    void requireToolResult(UUID messageId, UUID operationId);

    List<UUID> listRequiredToolResults(@Param("turnId") UUID turnId);

    @org.apache.ibatis.annotations.MapKey("id")
    Map<String, Turn.Proposal> existingProposals(UUID turnId, List<Turn.Proposal> proposals);

    void insertTools(List<ToolRow> rows);

    Optional<ToolRow> dispatchTool(@Param("operationId") UUID operationId);

    Optional<ToolRow> settleTool(UUID operationId, String state, String reason, String receipt);

    int settlePending(UUID turnId, String from, String state, String reason, int seconds);

    void insertTurn(UUID id, UUID conversationId, String entry, long sequence, String provider, String model,
                    String configuration, WebSearch webSearch);

    Optional<UUID> lockConversation(@Param("id") UUID id);

    long nextMessageSequence(@Param("conversationId") UUID conversationId);

    Message newReply(Turn turn);

    Message insertMessage(UUID id, UUID conversationId, UUID turnId, long sequence, String role, UUID clientId,
                          String text);

    Optional<Long> runningSteerThrough(@Param("turnId") UUID turnId);

    default boolean isRunning(UUID turnId) {
        return runningSteerThrough(turnId).isPresent();
    }

    void endTurn(UUID turnId, String state, String reason, int seconds);

    void insertEvent(UUID turnId, int seconds, String kind, String payload);

    record EventRow(long sequence, String kind, String payload) {}
    record ExistingMessage(UUID messageId, UUID turnId, String text, String provider, String model,
                           UUID requiredToolResult, String deliveryFingerprint) {}
    record QueueItem(@com.fasterxml.jackson.annotation.JsonIgnore UUID conversationId, UUID messageId, UUID turnId, long position, long version, String text, String provider, String model, String reasoningEffort) {}
    record ClaimedTurn(UUID id, String provider, String model, String configuration, String owner, UUID resumedFrom, WebSearch webSearch, String entry) {}
    record ToolAccess(boolean allowed, long version) {}
    record ToolRow(UUID conversationId, UUID operationId, UUID turnId, int step, int batchIndex, String callId, String tool,
                   Integer definitionVersion, long accessVersion, String argumentHash,
                   String state, String reason, String receipt) {}
}
