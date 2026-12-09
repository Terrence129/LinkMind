package com.linkmind.conversation;

import com.linkmind.conversation.ConversationStore.Conversation;
import com.linkmind.conversation.ConversationStore.Message;
import com.linkmind.conversation.ConversationStore.Snapshot;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
public interface ConversationMapper {
    List<Conversation> listConversations(@Param("owner") String owner);

    Conversation insertChat(@Param("owner") String owner, @Param("id") UUID id);

    void insertMainIfMissing(@Param("owner") String owner, @Param("id") UUID id);

    Conversation findMain(@Param("owner") String owner);

    Optional<Conversation> findOwnedConversation(@Param("owner") String owner, @Param("id") UUID id,
                                                  @Param("lock") boolean lock);

    List<Message> listMessages(@Param("conversationId") UUID conversationId);

    List<Snapshot> listTurns(@Param("conversationId") UUID conversationId);

    List<Message> listReplies(@Param("turnId") UUID turnId);

    Optional<Snapshot> findOwnedTurn(@Param("owner") String owner, @Param("turnId") UUID turnId);

    List<EventRow> listEvents(@Param("turnId") UUID turnId, @Param("after") long after);

    Optional<ExistingMessage> findSubmittedMessage(@Param("conversationId") UUID conversationId,
                                                    @Param("clientId") UUID clientId);

    Optional<Snapshot> findPendingTail(@Param("conversationId") UUID conversationId);

    void updateTitle(@Param("id") UUID id, @Param("title") String title);

    void cancelUnfinishedCalls(@Param("turnId") UUID turnId, @Param("reason") String reason);

    Optional<UUID> lockNextQueuedConversation(@Param("owners") Set<String> owners);

    Optional<ClaimedTurn> claimNextTurn(@Param("conversationId") UUID conversationId);

    long lastMessageSequence(@Param("conversationId") UUID conversationId);

    List<Message> listModelContext(@Param("conversationId") UUID conversationId, @Param("turnId") UUID turnId,
                                   @Param("cutoff") long cutoff);

    int nextCallSequence(@Param("turnId") UUID turnId);

    void insertModelCall(@Param("turnId") UUID turnId, @Param("sequence") int sequence,
                         @Param("purpose") String purpose, @Param("cutoff") long cutoff,
                         @Param("messageIds") String messageIds, @Param("assistantId") UUID assistantId);

    void markCallAccepted(@Param("turnId") UUID turnId, @Param("step") int step);

    List<UUID> markUserMessagesConsumed(@Param("turnId") UUID turnId, @Param("step") int step,
                                        @Param("cutoff") long cutoff);

    void appendMessageText(@Param("id") UUID id, @Param("text") String text);

    void finishCall(@Param("turnId") UUID turnId, @Param("step") int step,
                    @Param("reason") String reason, @Param("usage") String usage);

    boolean hasFollowUp(@Param("turnId") UUID turnId, @Param("cutoff") long cutoff);

    void insertTurn(@Param("id") UUID id, @Param("conversationId") UUID conversationId, @Param("entry") String entry,
                    @Param("sequence") long sequence, @Param("provider") String provider, @Param("model") String model,
                    @Param("configuration") String configuration);

    Optional<UUID> lockConversation(@Param("id") UUID id);

    long nextMessageSequence(@Param("conversationId") UUID conversationId);

    Message insertMessage(@Param("id") UUID id, @Param("conversationId") UUID conversationId,
                          @Param("turnId") UUID turnId, @Param("sequence") long sequence, @Param("role") String role,
                          @Param("clientId") UUID clientId, @Param("text") String text);

    boolean isRunning(@Param("turnId") UUID turnId);

    void endTurn(@Param("turnId") UUID turnId, @Param("state") String state, @Param("reason") String reason);

    long nextEventSequence(@Param("turnId") UUID turnId);

    void insertEvent(@Param("turnId") UUID turnId, @Param("sequence") long sequence, @Param("kind") String kind,
                     @Param("payload") String payload);

    record EventRow(long sequence, String kind, String payload) {}
    record ExistingMessage(UUID messageId, UUID turnId, String text, String provider, String model) {}
    record ClaimedTurn(UUID id, String provider, String model, String configuration) {}
}
