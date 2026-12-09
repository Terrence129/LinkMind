package com.linkmind.conversation;

import com.linkmind.conversation.ConversationMapper.ExistingMessage;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ConversationStore {
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final ModelCatalog models;

    public ConversationStore(ConversationMapper mapper, ObjectMapper json, ModelCatalog models) {
        this.mapper = mapper;
        this.json = json;
        this.models = models;
    }

    public List<Conversation> list(String owner) {
        return mapper.listConversations(owner);
    }

    public Conversation create(String owner) {
        return mapper.insertChat(owner, UUID.randomUUID());
    }

    @Transactional
    public Conversation main(String owner) {
        mapper.insertMainIfMissing(owner, UUID.randomUUID());
        return mapper.findMain(owner);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(String owner, UUID conversationId) {
        Conversation conversation = ownedConversation(owner, conversationId, false);
        return new History(conversation, mapper.listMessages(conversationId), mapper.listTurns(conversationId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TurnView view(String owner, UUID turnId) {
        Snapshot turn = ownedTurn(owner, turnId);
        return new TurnView(turn, mapper.listReplies(turnId));
    }

    public Snapshot ownedTurn(String owner, UUID turnId) {
        return mapper.findOwnedTurn(owner, turnId).orElseThrow(ConversationStore::notFound);
    }

    public List<Event> events(UUID turnId, long after) {
        return mapper.listEvents(turnId, after).stream()
                .map(row -> new Event(row.sequence(), row.kind(), json.readTree(row.payload())))
                .toList();
    }

    @Transactional
    public Receipt submit(String owner, UUID id, Submission input) {
        Conversation conversation = ownedConversation(owner, id, true);
        if (input.clientMessageId() == null || input.text() == null || input.text().isBlank()
                || input.text().length() > 20_000 || input.text().indexOf(0) >= 0
                || input.provider() == null || input.model() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效消息并选择模型");
        }
        Choice choice = new Choice(input.provider(), input.model());
        Optional<ExistingMessage> existing = mapper.findSubmittedMessage(id, input.clientMessageId());
        if (existing.isPresent()) {
            ExistingMessage original = existing.get();
            if (!original.text().equals(input.text())
                    || !original.provider().equals(choice.provider()) || !original.model().equals(choice.model())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此发送标识已用于不同的消息或模型");
            }
            return new Receipt(original.messageId(), original.turnId());
        }

        Settings settings = models.settings(choice);
        long sequence = mapper.nextMessageSequence(id);
        // Only the tail can accept a follow-up. A later model selection keeps its place in the queue.
        UUID turnId = mapper.findPendingTail(id)
                .filter(turn -> turn.provider().equals(choice.provider()) && turn.model().equals(choice.model()))
                .map(Snapshot::id).orElseGet(() -> createTurn(conversation, sequence, choice, settings));
        Message message = mapper.insertMessage(UUID.randomUUID(), id, turnId, sequence, "user", input.clientMessageId(), input.text());
        appendEvent(turnId, "message", message);
        if (sequence == 1 && conversation.entry().equals("CHAT")) {
            int end = input.text().offsetByCodePoints(0, Math.min(32, input.text().codePointCount(0, input.text().length())));
            mapper.updateTitle(id, input.text().substring(0, end).strip());
        }
        return new Receipt(message.id(), turnId);
    }

    @Transactional
    public Snapshot cancel(String owner, UUID turnId) {
        Snapshot turn = ownedTurn(owner, turnId);
        ownedConversation(owner, turn.conversationId(), true);
        turn = ownedTurn(owner, turnId);
        if (!turn.terminal()) {
            String reason = turn.state().equals("QUEUED") ? "CANCELLED_QUEUED" : "CANCELLED_BY_USER";
            mapper.cancelUnfinishedCalls(turnId, reason);
            endTurn(turnId, "CANCELLED", reason);
        }
        return ownedTurn(owner, turnId);
    }

    @Transactional
    public Optional<Work> claim(Set<String> owners) {
        Optional<UUID> conversationId = mapper.lockNextQueuedConversation(owners);
        if (conversationId.isEmpty()) {
            return Optional.empty();
        }
        UUID id = conversationId.get();
        // Recheck in a new statement after taking the same conversation lock used by submit and cancel.
        Optional<Work> work = mapper.claimNextTurn(id).map(turn -> new Work(turn.id(), id,
                new Choice(turn.provider(), turn.model()), json.readValue(turn.configuration(), Settings.class)));
        work.ifPresent(item -> appendEvent(item.turnId(), "state", new Transition("RUNNING", null)));
        return work;
    }

    @Transactional
    public Optional<Step> prepare(Work work) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return Optional.empty();
        }
        long cutoff = mapper.lastMessageSequence(work.conversationId());
        List<Message> context = mapper.listModelContext(work.conversationId(), work.turnId(), cutoff);
        int sequence = mapper.nextCallSequence(work.turnId());
        long replySequence = mapper.nextMessageSequence(work.conversationId());
        Message assistant = mapper.insertMessage(UUID.randomUUID(), work.conversationId(), work.turnId(),
                replySequence, "assistant", null, "");
        String messageIds = json.writeValueAsString(context.stream().map(Message::id).toList());
        mapper.insertModelCall(work.turnId(), sequence, sequence == 1 ? "INITIAL" : "FOLLOW_UP",
                cutoff, messageIds, assistant.id());
        return Optional.of(new Step(sequence, cutoff, context, assistant));
    }

    @Transactional
    public boolean accepted(Work work, Step step) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return false;
        }
        mapper.markCallAccepted(work.turnId(), step.number());
        List<UUID> consumed = mapper.markUserMessagesConsumed(work.turnId(), step.number(), step.cutoff());
        appendEvent(work.turnId(), "accepted", new Progress(step.number(), consumed));
        return true;
    }

    @Transactional
    public boolean delta(Work work, Step step, String text) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return false;
        }
        Message assistant = step.assistant();
        mapper.appendMessageText(assistant.id(), text);
        appendEvent(work.turnId(), "delta", new Delta(assistant.id(), assistant.sequence(), text));
        return true;
    }

    @Transactional
    public boolean finish(Work work, Step step, String reason, JsonNode usage) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return false;
        }
        mapper.finishCall(work.turnId(), step.number(), reason, usage == null ? null : json.writeValueAsString(usage));
        if (!"STOP".equals(reason)) {
            endTurn(work.turnId(), "FAILED", reason);
            return false;
        }
        boolean followUp = mapper.hasFollowUp(work.turnId(), step.cutoff());
        if (!followUp) {
            endTurn(work.turnId(), "COMPLETED", reason);
        }
        return followUp;
    }

    private UUID createTurn(Conversation conversation, long sequence, Choice choice, Settings settings) {
        UUID id = UUID.randomUUID();
        mapper.insertTurn(id, conversation.id(), conversation.entry(), sequence, choice.provider(), choice.model(),
                json.writeValueAsString(settings));
        return id;
    }

    private Conversation ownedConversation(String owner, UUID id, boolean lock) {
        return mapper.findOwnedConversation(owner, id, lock).orElseThrow(ConversationStore::notFound);
    }

    private void lock(UUID id) {
        mapper.lockConversation(id).orElseThrow(ConversationStore::notFound);
    }

    private void endTurn(UUID turnId, String state, String reason) {
        mapper.endTurn(turnId, state, reason);
        appendEvent(turnId, "terminal", new Transition(state, reason));
    }

    private void appendEvent(UUID turnId, String kind, Object payload) {
        long sequence = mapper.nextEventSequence(turnId);
        mapper.insertEvent(turnId, sequence, kind, json.writeValueAsString(payload));
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该会话或轮次");
    }

    public record Conversation(UUID id, String entry, String title, OffsetDateTime updatedAt) {}
    public record Submission(UUID clientMessageId, String text, String provider, String model) {}
    public record Receipt(UUID messageId, UUID turnId) {}
    public record Message(UUID id, UUID turnId, long sequence, String role, String text, Integer modelStep, UUID clientMessageId) {}
    public record History(Conversation conversation, List<Message> messages, List<Snapshot> turns) {}
    public record TurnView(Snapshot turn, List<Message> replies) {}
    public record Snapshot(UUID id, UUID conversationId, String provider, String model, String state, String reason, long cursor) {
        public boolean terminal() {
            return !state.equals("QUEUED") && !state.equals("RUNNING");
        }
    }
    public record Event(long sequence, String kind, JsonNode payload) {}
    public record Transition(String state, String reason) {}
    public record Progress(int step, List<UUID> messageIds) {}
    public record Delta(UUID messageId, long sequence, String text) {}
    public record Work(UUID turnId, UUID conversationId, Choice choice, Settings settings) {}
    public record Step(int number, long cutoff, List<Message> context, Message assistant) {}
}
