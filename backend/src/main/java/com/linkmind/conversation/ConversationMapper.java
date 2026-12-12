package com.linkmind.conversation;

import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn.Snapshot;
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

    Session insertChat(@Param("owner") String owner, @Param("id") UUID id);

    void insertMainIfMissing(@Param("owner") String owner, @Param("id") UUID id);

    Session findMain(@Param("owner") String owner);

    Optional<Session> findOwnedConversation(@Param("owner") String owner, @Param("id") UUID id,
                                                  @Param("lock") boolean lock);

    List<Message> listMessages(@Param("conversationId") UUID conversationId);

    List<Snapshot> listTurns(@Param("conversationId") UUID conversationId);

    List<Message> listReplies(@Param("turnId") UUID turnId);

    Optional<Snapshot> findOwnedTurn(@Param("owner") String owner, @Param("turnId") UUID turnId);

    List<Turn.ReasoningPart> listReasoning(@Param("conversationId") UUID conversationId,
                                                        @Param("turnId") UUID turnId);
    void markNativeSteer(@Param("turnId") UUID turnId, @Param("call") int call, @Param("through") Long through);
    boolean hasPendingNativeSteer(@Param("turnId") UUID turnId);
    boolean needsSteerReceipt(@Param("turnId") UUID turnId, @Param("after") long after, @Param("through") long through);
    void appendReasoning(@Param("turnId") UUID turnId, @Param("call") int call, @Param("block") String block,
                         @Param("text") String text);
    int settleReasoning(@Param("turnId") UUID turnId, @Param("call") int call, @Param("outcome") String outcome);
    Message moveQueuedMessage(@Param("id") UUID id, @Param("turnId") UUID turnId, @Param("sequence") long sequence);

    List<EventRow> listEvents(@Param("turnId") UUID turnId, @Param("after") long after);

    Optional<ExistingMessage> findSubmittedMessage(@Param("conversationId") UUID conversationId,
                                                    @Param("clientId") UUID clientId);

    Optional<Snapshot> findRunning(@Param("conversationId") UUID conversationId);
    Optional<Snapshot> findScopedTurn(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId);
    void prioritizeTurn(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId);

    Optional<Snapshot> findPendingTail(@Param("conversationId") UUID conversationId);

    void updateTitle(@Param("id") UUID id, @Param("title") String title);

    void cancelUnfinishedCalls(@Param("turnId") UUID turnId, @Param("reason") String reason);

    Optional<UUID> lockNextQueuedConversation(@Param("owners") Set<String> owners, @Param("workerSlot") boolean workerSlot);

    Optional<ClaimedTurn> claimNextTurn(@Param("conversationId") UUID conversationId, @Param("worker") UUID worker,
                                        @Param("seconds") int seconds);

    Optional<Snapshot> renewWorker(@Param("turnId") UUID turnId, @Param("worker") UUID worker, @Param("seconds") int seconds);
    void releaseWorker(@Param("turnId") UUID turnId, @Param("worker") UUID worker);
    void clearOrphan(@Param("turnId") UUID turnId);
    Optional<Orphan> lockOrphan(@Param("owners") Set<String> owners);
    void truncateReplies(@Param("turnId") UUID turnId, @Param("cursor") long cursor);
    Optional<UUID> findRecovery(@Param("source") UUID source);
    Optional<UUID> findRecoveryOperation(@Param("conversationId") UUID conversationId, @Param("operation") UUID operation);
    void setRecovery(@Param("turnId") UUID turnId, @Param("source") UUID source);
    void saveRecoveryOperation(@Param("conversationId") UUID conversationId, @Param("operation") UUID operation,
                               @Param("source") UUID source, @Param("successor") UUID successor);
    int initializeRetention(@Param("seconds") int seconds);
    Optional<UUID> lockExpiredEvents(@Param("scope") UUID scope);
    int pruneEvents(@Param("turnId") UUID turnId, @Param("limit") int limit);
    List<SettingsRow> readSettings(@Param("owner") String owner, @Param("provider") String provider, @Param("model") String model);
    void writeSettings(@Param("owner") String owner, @Param("provider") String provider, @Param("model") String model,
                       @Param("settings") String settings);
    void deleteSettings(@Param("owner") String owner, @Param("provider") String provider, @Param("model") String model);
    void recordCallInput(@Param("turnId") UUID turnId, @Param("step") int step, @Param("ids") String ids,
                         @Param("sourceIds") String sourceIds, @Param("summary") UUID summary, @Param("tokens") Integer tokens);
    void recordUsage(@Param("turnId") UUID turnId, @Param("step") int step, @Param("usage") String usage);
    void finishOpenCall(@Param("turnId") UUID turnId, @Param("step") int step,
                        @Param("reason") String reason, @Param("usage") String usage);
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

    void recordCost(@Param("turnId") UUID turnId, @Param("step") int step, @Param("cost") java.math.BigDecimal cost);
    List<SummaryRow> listSummaries(@Param("conversationId") UUID conversationId, @Param("cutoff") long cutoff);
    void insertSummary(@Param("row") SummaryRow row);
    record SettingsRow(String provider, String settings) {}
    record Orphan(UUID id, UUID conversationId, String state) {}
    record SummaryRow(UUID id, UUID conversationId, UUID turnId, int callSequence, String sourceIds,
                      String sourceFingerprint, long firstSequence, long lastSequence, long accessVersion, String text) {}

    long deferredExecutionSequence(@Param("turnId") UUID turnId);

    void setExecutionSequence(@Param("turnId") UUID turnId, @Param("sequence") long sequence);

    List<QueueItem> listQueue(@Param("conversationId") UUID conversationId);

    void setDeferred(@Param("turnId") UUID turnId);

    void updateQueuePosition(@Param("turnId") UUID turnId, @Param("position") long position);

    void editQueuedMessage(@Param("messageId") UUID messageId, @Param("text") String text);

    void recordDelivery(@Param("messageId") UUID messageId, @Param("fingerprint") String fingerprint);

    void markSteer(@Param("turnId") UUID turnId, @Param("sequence") long sequence);

    long steerThrough(@Param("turnId") UUID turnId);

    List<UUID> listSteeredReplies(@Param("conversationId") UUID conversationId);

    long lastMessageSequence(@Param("conversationId") UUID conversationId);

    boolean inputsCurrent(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId,
                          @Param("cutoff") long cutoff, @Param("versions") String versions, @Param("prefix") boolean prefix);

    List<Message> steerMessages(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId,
                                @Param("cutoff") long cutoff, @Param("after") long after);

    List<Message> listModelContext(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId,
                                   @Param("cutoff") long cutoff);

    int nextCallSequence(@Param("turnId") UUID turnId);

    void insertModelCall(@Param("turnId") UUID turnId, @Param("sequence") int sequence,
                         @Param("purpose") String purpose, @Param("cutoff") long cutoff,
                         @Param("messageIds") String messageIds, @Param("assistantId") UUID assistantId,
                         @Param("toolDefinitions") String toolDefinitions, @Param("toolResultIds") String toolResultIds);

    void markCallAccepted(@Param("turnId") UUID turnId, @Param("step") int step);

    List<UUID> markUserMessagesConsumed(@Param("turnId") UUID turnId, @Param("step") int step,
                                        @Param("ids") String ids);

    @org.apache.ibatis.annotations.Select("SELECT EXISTS(SELECT FROM conversation_message WHERE id=#{id} AND text='')")
    boolean replyEmpty(UUID id);

    void appendMessageText(@Param("id") UUID id, @Param("text") String text);

    void finishCall(@Param("turnId") UUID turnId, @Param("step") int step,
                    @Param("reason") String reason, @Param("usage") String usage);

    boolean hasFollowUp(@Param("turnId") UUID turnId, @Param("cutoff") long cutoff);

    boolean hasUnseenInput(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId,
                           @Param("step") int step);

    boolean hasQueuedTurn(@Param("conversationId") UUID conversationId);

    ToolAccess toolAccess(@Param("conversationId") UUID conversationId);

    Optional<ToolRow> findTool(@Param("turnId") UUID turnId, @Param("callId") String callId);

    List<ToolRow> listTools(@Param("conversationId") UUID conversationId);

    List<ToolRow> listTurnTools(@Param("turnId") UUID turnId);

    boolean hasPriorEffect(@Param("conversationId") UUID conversationId, @Param("row") ToolRow row);

    List<UUID> listInterruptedTurns(@Param("conversationId") UUID conversationId);

    boolean ownsToolResult(@Param("conversationId") UUID conversationId, @Param("operationId") UUID operationId);

    void requireToolResult(@Param("messageId") UUID messageId, @Param("operationId") UUID operationId);

    List<UUID> listRequiredToolResults(@Param("turnId") UUID turnId);

    void insertTool(@Param("row") ToolRow row);

    void dispatchTool(@Param("operationId") UUID operationId);

    void settleTool(@Param("operationId") UUID operationId, @Param("state") String state,
                    @Param("reason") String reason, @Param("receipt") String receipt);

    void insertTurn(@Param("id") UUID id, @Param("conversationId") UUID conversationId, @Param("entry") String entry,
                    @Param("sequence") long sequence, @Param("provider") String provider, @Param("model") String model,
                    @Param("configuration") String configuration);

    Optional<UUID> lockConversation(@Param("id") UUID id);

    long nextMessageSequence(@Param("conversationId") UUID conversationId);

    Message insertMessage(@Param("id") UUID id, @Param("conversationId") UUID conversationId,
                          @Param("turnId") UUID turnId, @Param("sequence") long sequence, @Param("role") String role,
                          @Param("clientId") UUID clientId, @Param("text") String text);

    boolean isRunning(@Param("turnId") UUID turnId);

    void endTurn(@Param("turnId") UUID turnId, @Param("state") String state, @Param("reason") String reason, @Param("seconds") int seconds);

    long nextEventSequence(@Param("turnId") UUID turnId, @Param("seconds") int seconds);

    void insertEvent(@Param("turnId") UUID turnId, @Param("sequence") long sequence, @Param("kind") String kind,
                     @Param("payload") String payload);

    record EventRow(long sequence, String kind, String payload) {}
    record ExistingMessage(UUID messageId, UUID turnId, String text, String provider, String model,
                           UUID requiredToolResult, String deliveryFingerprint) {}
    record QueueItem(UUID messageId, UUID turnId, long position, long version, String text, String provider, String model, String reasoningEffort) {}
    record ClaimedTurn(UUID id, String provider, String model, String configuration, String owner, UUID resumedFrom) {}
    record ToolAccess(boolean allowed, long version) {}
    record ToolRow(UUID operationId, UUID turnId, int step, int batchIndex, String callId, String tool,
                   Integer definitionVersion, long accessVersion, String argumentHash,
                   String state, String reason, String receipt) {}
}
