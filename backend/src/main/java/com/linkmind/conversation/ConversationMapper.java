package com.linkmind.conversation;

import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.WebSearch;
import com.linkmind.conversation.turn.Turn;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
public interface ConversationMapper {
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
    void appendReasoning(UUID turnId, int call, String block, String text);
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

    boolean tryLockAdmission();
    Optional<UUID> lockNextQueuedConversation(Set<String> owners, int capacity);

    Optional<ClaimedTurn> claimNextTurn(UUID conversationId, UUID worker, int seconds);

    Optional<Snapshot> renewWorker(UUID turnId, UUID worker, int seconds);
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
    void recordCallInput(UUID turnId, int step, String ids, String sourceIds, UUID summary, Integer tokens);
    void recordUsage(UUID turnId, int step, String usage);
    void finishOpenCall(UUID turnId, int step, String reason, String usage);
    @org.apache.ibatis.annotations.Update("""
            UPDATE conversation_model_call SET decision_number=#{decision},retry_of=#{prior},retry_delay_ms=#{delay}
            WHERE turn_id=#{turn} AND sequence=#{number}
            """)
    void recordAttempt(UUID turn,int number,int decision,Integer prior,Integer delay);

    @org.apache.ibatis.annotations.Update("""
            UPDATE conversation_model_call SET failure_detail=CAST(#{detail} AS jsonb)
            WHERE turn_id=#{turn} AND sequence=#{number}
            """)
    void recordFailure(UUID turn,int number,String detail);

    List<String> searchActivity(String owner, UUID conversationId, UUID turnId, long cutoff, long version,
                                String query, int offset, int limit);

    List<UUID> recoveryCandidates(@Param("turn") UUID turn);

    List<UUID> recoverySources(@Param("turn") UUID turn);

    List<UUID> recoverableReads(@Param("turn") UUID turn);

    void recordCost(UUID turnId, int step, java.math.BigDecimal cost);
    List<SummaryRow> listSummaries(UUID conversationId, long cutoff);
    void insertSummary(@Param("row") SummaryRow row);
    record SettingsRow(String provider, String settings) {}
    record Orphan(UUID id, UUID conversationId, String state) {}
    record SummaryRow(UUID id, UUID conversationId, UUID turnId, int callSequence, String sourceIds,
                      String sourceFingerprint, long firstSequence, long lastSequence, long accessVersion, String text) {}

    long deferredExecutionSequence(@Param("turnId") UUID turnId);

    void setExecutionSequence(UUID turnId, long sequence);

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

    int nextCallSequence(@Param("turnId") UUID turnId);

    void insertModelCall(UUID turnId, int sequence, String purpose, long cutoff, String messageIds,
                         UUID assistantId, String toolDefinitions, String toolResultIds);

    void markCallAccepted(UUID turnId, int step);

    List<UUID> markUserMessagesConsumed(UUID turnId, int step, String ids);

    @org.apache.ibatis.annotations.Select("SELECT EXISTS(SELECT FROM conversation_message WHERE id=#{id} AND text='')")
    boolean replyEmpty(UUID id);

    void appendMessageText(UUID id, String text);

    void finishCall(UUID turnId, int step, String reason, String usage);

    boolean hasFollowUp(UUID turnId, long cutoff);

    boolean hasUnseenInput(UUID conversationId, UUID turnId, int step);

    boolean hasQueuedTurn(@Param("conversationId") UUID conversationId);

    ToolAccess toolAccess(@Param("conversationId") UUID conversationId);

    Optional<ToolRow> findTool(UUID turnId, String callId);

    List<ToolRow> listTools(@Param("conversations") List<UUID> conversations);

    List<ToolRow> listTurnTools(@Param("turnId") UUID turnId);

    boolean hasPriorEffect(UUID conversationId, ToolRow row);

    List<UUID> listInterruptedTurns(@Param("conversationId") UUID conversationId);

    boolean ownsToolResult(UUID conversationId, UUID operationId);

    void requireToolResult(UUID messageId, UUID operationId);

    List<UUID> listRequiredToolResults(@Param("turnId") UUID turnId);

    void insertTool(@Param("row") ToolRow row);

    void dispatchTool(@Param("operationId") UUID operationId);

    void settleTool(UUID operationId, String state, String reason, String receipt);

    void insertTurn(UUID id, UUID conversationId, String entry, long sequence, String provider, String model,
                    String configuration, WebSearch webSearch);

    Optional<UUID> lockConversation(@Param("id") UUID id);

    long nextMessageSequence(@Param("conversationId") UUID conversationId);

    Message insertMessage(UUID id, UUID conversationId, UUID turnId, long sequence, String role, UUID clientId,
                          String text);

    boolean isRunning(@Param("turnId") UUID turnId);

    void endTurn(UUID turnId, String state, String reason, int seconds);

    long nextEventSequence(UUID turnId, int seconds);

    void insertEvent(UUID turnId, long sequence, String kind, String payload);

    record EventRow(long sequence, String kind, String payload) {}
    record ExistingMessage(UUID messageId, UUID turnId, String text, String provider, String model,
                           UUID requiredToolResult, String deliveryFingerprint) {}
    record QueueItem(@com.fasterxml.jackson.annotation.JsonIgnore UUID conversationId, UUID messageId, UUID turnId, long position, long version, String text, String provider, String model, String reasoningEffort) {}
    record ClaimedTurn(UUID id, String provider, String model, String configuration, String owner, UUID resumedFrom, WebSearch webSearch) {}
    record ToolAccess(boolean allowed, long version) {}
    record ToolRow(UUID conversationId, UUID operationId, UUID turnId, int step, int batchIndex, String callId, String tool,
                   Integer definitionVersion, long accessVersion, String argumentHash,
                   String state, String reason, String receipt) {}
}
