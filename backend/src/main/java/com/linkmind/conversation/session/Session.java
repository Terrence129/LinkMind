package com.linkmind.conversation.session;

import com.linkmind.Sha256;
import com.linkmind.conversation.ConversationMapper.QueueItem;
import com.linkmind.conversation.assistant.EntryCapabilities;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.work.WorkReferences;
import com.linkmind.conversation.turn.Turn.ReasoningPart;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.WebSearch;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.chat.DeepSeekText;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record Session(UUID id, String entry, String title, OffsetDateTime updatedAt) {
    /** Constructed only after resolving the actual session, actor and source operation. */
    public record Input(UUID sessionId, String entry, String owner, Choice choice, String text, UUID operation) {}

    public static boolean validText(String text, int length) {
        return text != null && !text.isBlank() && text.length() <= length && text.indexOf(0) == -1;
    }

    public enum Delivery { STEER, QUEUE, INTERRUPT_AND_SEND }
    public enum QueueAction { EDIT, REMOVE, UP, DOWN, STEER }
    public record Submission(UUID clientMessageId, String text, String provider, String model, UUID requiredToolResult,
                             Quote quote, Delivery delivery, UUID targetTurnId, Long renderedThrough,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             String reasoningEffort,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             AudienceDraft.Selection draftSelection,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             WebSearch webSearch,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             UUID voiceClip,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                             List<UUID> attachments,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                             List<UUID> privateInputRefs,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             ResultLink.Selection resultSelection,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             WorkReferences.Reference workReference) {
        public Submission(UUID clientMessageId, String text, String provider, String model, UUID requiredToolResult,
                          Quote quote, Delivery delivery, UUID targetTurnId, Long renderedThrough, String reasoningEffort,
                          AudienceDraft.Selection draftSelection, WebSearch webSearch, UUID voiceClip, List<UUID> attachments) {
            this(clientMessageId, text, provider, model, requiredToolResult, quote, delivery, targetTurnId,
                    renderedThrough, reasoningEffort, draftSelection, webSearch, voiceClip, attachments, null, null, null);
        }
        public Submission {
            if (attachments!=null && !attachments.isEmpty() && (text==null || text.isBlank())) text="附件";
        }
    }
    public record QueueChange(QueueAction action, Long version, String text, UUID neighborId, UUID targetTurnId) {}
    public record Receipt(UUID messageId, UUID turnId) {}
    public record Message(UUID id, UUID turnId, long sequence, String role, String text, Integer modelStep, UUID clientMessageId) {
        @com.fasterxml.jackson.annotation.JsonProperty
        public String revision() { return digest(text); }
        // Keep the persisted revision and tool evidence intact when reading pre-filter replies.
        public String text() { return "assistant".equals(role) ? DeepSeekText.history(text) : text; }
        public String reference() { return "S" + sequence; }
    }
    /** The header and JSON body must describe the same repeatable-read snapshot. */
    public record WithDisclosure<T>(T body, String revision) {}

    public record History(Session conversation, List<Message> messages, List<Snapshot> turns, List<ToolProgress> tools,
                          boolean archived, Parent parent, List<QueueItem> queue, List<ReasoningPart> reasoning,
                          UUID externalRunningTurn, List<ResultLink> results, EntryCapabilities capabilities) {
        public History(Session conversation, List<Message> messages, List<Snapshot> turns, List<ToolProgress> tools,
                       boolean archived, Parent parent, List<QueueItem> queue, List<ReasoningPart> reasoning,
                       UUID externalRunningTurn) {
            this(conversation, messages, turns, tools, archived, parent, queue, reasoning, externalRunningTurn, List.of(), null);
        }
    }
    public record Quote(UUID messageId, String revision, int start, int end,
                        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                        Boolean feedback) {
        public Quote { if (Boolean.FALSE.equals(feedback)) feedback = null; }
    }
    public record ForkRequest(UUID operationId, UUID messageId, String revision, String provider, String model, String text,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             String reasoningEffort,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             WebSearch webSearch) {}
    public record ForkReceipt(UUID conversationId, UUID turnId) {}
    public record Parent(UUID conversationId, UUID messageId, long cutoff) {}
    public record SearchCursor(OffsetDateTime before, UUID beforeId) {}
    public record Hit(UUID conversationId, String title, boolean archived, UUID messageId, String snippet, OffsetDateTime hitAt) {}
    public record SearchPage(List<Hit> hits, SearchCursor next) {}

    public static String digest(String text) {
        return Sha256.hex(text);
    }
}
