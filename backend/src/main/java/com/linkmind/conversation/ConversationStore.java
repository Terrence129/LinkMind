package com.linkmind.conversation;

import com.linkmind.action.RoomTools;
import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.action.RoomTools.Tool;
import com.linkmind.conversation.ConversationMapper.ExistingMessage;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelClient.Result;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ConversationStore {
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final ModelCatalog models;
    private final RoomTools tools;

    public ConversationStore(ConversationMapper mapper, ObjectMapper json, ModelCatalog models, RoomTools tools) {
        this.mapper = mapper;
        this.json = json;
        this.models = models;
        this.tools = tools;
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
        return new History(conversation, mapper.listMessages(conversationId), mapper.listTurns(conversationId),
                publicProgress(mapper.listTools(conversationId)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TurnView view(String owner, UUID turnId) {
        Snapshot turn = ownedTurn(owner, turnId);
        return new TurnView(turn, mapper.listReplies(turnId), publicProgress(mapper.listTurnTools(turnId)));
    }

    public Snapshot ownedTurn(String owner, UUID turnId) {
        return mapper.findOwnedTurn(owner, turnId).orElseThrow(ConversationStore::notFound);
    }

    public List<Event> events(UUID turnId, long after) {
        return mapper.listEvents(turnId, after).stream()
                .map(row -> new Event(row.sequence(), row.kind(), json.readTree(row.payload())))
                .toList();
    }

    /**
     * Records a user message and its event in one transaction for background processing.
     * An exact retry within the same conversation returns the original receipt.
     */
    @Transactional
    public Receipt submit(String owner, UUID id, Submission input) {
        // Verify ownership and hold the conversation lock through deduplication and turn selection.
        Conversation conversation = ownedConversation(owner, id, true);
        if (input.clientMessageId() == null || input.text() == null || input.text().isBlank()
                || input.text().length() > 20_000 || input.text().indexOf(0) >= 0
                || input.provider() == null || input.model() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效消息并选择模型");
        }
        Choice choice = new Choice(input.provider(), input.model());

        // Resolve retries before checking the current model catalog or allocating a new sequence.
        Optional<ExistingMessage> existing = mapper.findSubmittedMessage(id, input.clientMessageId());
        if (existing.isPresent()) {
            ExistingMessage original = existing.get();
            if (!original.text().equals(input.text())
                    || !original.provider().equals(choice.provider()) || !original.model().equals(choice.model())
                    || !Objects.equals(original.requiredToolResult(), input.requiredToolResult())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此发送标识已用于不同的消息或模型");
            }
            return new Receipt(original.messageId(), original.turnId());
        }

        Settings settings = models.settings(choice);
        if (input.requiredToolResult() != null && !mapper.ownsToolResult(id, input.requiredToolResult())) {
            throw notFound();
        }
        long sequence = mapper.nextMessageSequence(id);
        // Consider only the latest unfinished turn so a new message cannot jump ahead of a queued turn.
        UUID turnId = mapper.findPendingTail(id)
                .filter(turn -> turn.provider().equals(choice.provider()) && turn.model().equals(choice.model()))
                .map(Snapshot::id).orElseGet(() -> createTurn(conversation, sequence, choice, settings));

        Message message = mapper.insertMessage(UUID.randomUUID(), id, turnId, sequence, "user", input.clientMessageId(), input.text());
        if (input.requiredToolResult() != null) {
            mapper.requireToolResult(message.id(), input.requiredToolResult());
        }
        // Save the SSE event in the same transaction as the message so readers see both after commit.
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
            skipUnstarted(turnId, reason);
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
                turn.owner(), new Choice(turn.provider(), turn.model()), json.readValue(turn.configuration(), Settings.class)));
        work.ifPresent(item -> appendEvent(item.turnId(), "state", new Transition("RUNNING", null)));
        return work;
    }

    @Transactional
    public Optional<Step> prepare(Work work, Map<UUID, NativeUse> nativeUses, boolean continuingTools) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return Optional.empty();
        }
        long cutoff = mapper.lastMessageSequence(work.conversationId());
        var access = mapper.toolAccess(work.conversationId());
        List<Tool> configured = tools.available(work.owner());
        boolean queued = mapper.hasQueuedTurn(work.conversationId());
        List<Definition> definitions = access.allowed() && work.settings().protocol() != ModelCatalog.Protocol.COMPATIBLE_TEXT
                ? configured.stream().filter(tool -> !tool.externalEffect() || !queued).map(Tool::definition).toList()
                : List.of();
        List<Message> context = mapper.listModelContext(work.conversationId(), work.turnId(), cutoff);
        List<ToolProgress> facts = configured.isEmpty() || !access.allowed() ? List.of()
                : mapper.listTools(work.conversationId()).stream()
                        .filter(row -> !row.turnId().equals(work.turnId()) && row.accessVersion() == access.version())
                        .filter(row -> row.state().equals("SUCCEEDED") || row.state().equals("UNKNOWN"))
                        .map(this::progress).toList();
        var usedOperations = new LinkedHashSet<UUID>();
        facts.forEach(fact -> usedOperations.add(fact.operationId()));
        var nativeReplies = new HashSet<UUID>();
        for (Message message : context) {
            NativeUse use = nativeUses.get(message.id());
            if (use != null && use.accessVersion() == access.version() && (access.allowed() || !use.includesReceipt())) {
                nativeReplies.add(message.id());
                if (use.includesReceipt()) {
                    usedOperations.addAll(use.operations());
                }
            }
        }
        if (!usedOperations.containsAll(mapper.listRequiredToolResults(work.turnId()))) {
            endTurn(work.turnId(), "FAILED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }
        List<UUID> messageIds = context.stream()
                .filter(message -> !message.text().isEmpty() || nativeReplies.contains(message.id())).map(Message::id).toList();
        int sequence = mapper.nextCallSequence(work.turnId());
        long replySequence = mapper.nextMessageSequence(work.conversationId());
        Message assistant = mapper.insertMessage(UUID.randomUUID(), work.conversationId(), work.turnId(),
                replySequence, "assistant", null, "");
        String purpose = sequence == 1 ? "INITIAL" : continuingTools ? "TOOL_CONTINUATION" : "FOLLOW_UP";
        String savedIds = json.writeValueAsString(messageIds);
        mapper.insertModelCall(work.turnId(), sequence, purpose, cutoff, savedIds, assistant.id(),
                json.writeValueAsString(definitions), json.writeValueAsString(usedOperations));
        return Optional.of(new Step(sequence, cutoff, context, assistant, savedIds, definitions, access.version(), facts,
                Set.copyOf(nativeReplies), Set.copyOf(mapper.listInterruptedTurns(work.conversationId()))));
    }

    @Transactional
    public boolean accepted(Work work, Step step) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return false;
        }
        mapper.markCallAccepted(work.turnId(), step.number());
        List<UUID> consumed = mapper.markUserMessagesConsumed(work.turnId(), step.number(), step.messageIds());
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

    @Transactional
    public boolean saveProposals(Work work, Step step, Result result, List<Proposal> proposals) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return false;
        }
        var ids = new HashSet<String>();
        for (Proposal proposal : proposals) {
            Optional<ToolRow> existing = mapper.findTool(work.turnId(), proposal.id());
            if (!ids.add(proposal.id()) || existing.filter(row -> !row.tool().equals(proposal.name())
                    || !row.argumentHash().equals(proposal.fingerprint())).isPresent()) {
                mapper.finishCall(work.turnId(), step.number(), "TOOL_CALL_CONFLICT", usage(result));
                endTurn(work.turnId(), "FAILED", "TOOL_CALL_CONFLICT");
                return false;
            }
        }
        mapper.finishCall(work.turnId(), step.number(), result.reason(), usage(result));
        for (int index = 0; index < proposals.size(); index++) {
            Proposal proposal = proposals.get(index);
            if (mapper.findTool(work.turnId(), proposal.id()).isEmpty()) {
                Integer version = step.definitions().stream().filter(definition -> definition.name().equals(proposal.name()))
                        .map(Definition::version).findFirst().orElse(null);
                mapper.insertTool(new ToolRow(UUID.randomUUID(), work.turnId(), step.number(), index, proposal.id(),
                        proposal.name(), version, step.accessVersion(), proposal.fingerprint(), "PROPOSED", null, null));
            }
        }
        return true;
    }

    @Transactional
    public Dispatch authorizeTool(Work work, Step step, String callId, boolean validArguments, String budgetStop) {
        lock(work.conversationId());
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        var access = mapper.toolAccess(work.conversationId());
        if (!row.state().equals("PROPOSED")) {
            // The same provider call ID can't dispatch again. A new grant can't expose an old receipt.
            if (!access.allowed() || row.accessVersion() != access.version()) {
                return new Dispatch(redacted(row, "TOOL_ACCESS_CHANGED"), null);
            }
            return new Dispatch(progress(row), null);
        }
        Tool tool = tools.available(work.owner()).stream().filter(item -> item.definition().name().equals(row.tool()))
                .findFirst().orElse(null);
        String skipped = null;
        if (!mapper.isRunning(work.turnId())) {
            skipped = "CANCELLED_BY_USER";
        } else if (budgetStop != null) {
            skipped = budgetStop;
        } else if (!access.allowed() || row.accessVersion() != access.version()) {
            skipped = "TOOL_ACCESS_CHANGED";
        } else if (tool == null || row.definitionVersion() == null || tool.definition().version() != row.definitionVersion()) {
            skipped = "TOOL_NOT_DECLARED";
        } else if (!validArguments) {
            skipped = "TOOL_ARGUMENTS";
        } else if (tool.externalEffect() && mapper.hasUnseenInput(work.conversationId(), work.turnId(), step.number())) {
            skipped = "NEW_INPUT";
        } else if (tool.externalEffect() && mapper.hasPriorEffect(work.conversationId(), row)) {
            skipped = "TOOL_ALREADY_DISPATCHED";
        }
        if (skipped != null) {
            return new Dispatch(settle(row, new Outcome("SKIPPED", skipped, null)), null);
        }
        mapper.dispatchTool(row.operationId());
        ToolProgress progress = progress(mapper.findTool(work.turnId(), callId).orElseThrow());
        appendEvent(work.turnId(), "tool", progress);
        return new Dispatch(progress, tool);
    }

    @Transactional
    public ToolProgress settleTool(Work work, String callId, Outcome outcome) {
        lock(work.conversationId());
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        ToolProgress result = settle(row, outcome);
        var access = mapper.toolAccess(work.conversationId());
        return access.allowed() && access.version() == row.accessVersion() ? result : redacted(row, "TOOL_ACCESS_CHANGED");
    }

    @Transactional
    public void fail(Work work, String reason) {
        lock(work.conversationId());
        if (mapper.isRunning(work.turnId())) {
            mapper.cancelUnfinishedCalls(work.turnId(), reason);
            skipUnstarted(work.turnId(), reason);
            endTurn(work.turnId(), "FAILED", reason);
        }
        // The worker is exiting without a confirmed outcome for these admitted operations.
        for (ToolRow row : mapper.listTurnTools(work.turnId())) {
            if ("DISPATCHED".equals(row.state())) {
                settle(row, new Outcome("UNKNOWN", "TOOL_RECEIPT_MISSING", null));
            }
        }
    }

    private void skipUnstarted(UUID turnId, String reason) {
        for (ToolRow row : mapper.listTurnTools(turnId)) {
            if ("PROPOSED".equals(row.state())) {
                settle(row, new Outcome("SKIPPED", reason, null));
            }
        }
    }

    private ToolProgress settle(ToolRow row, Outcome outcome) {
        if (!row.state().equals("PROPOSED") && !row.state().equals("DISPATCHED")) {
            return progress(row);
        }
        mapper.settleTool(row.operationId(), outcome.state(), outcome.reason(),
                outcome.receipt() == null ? null : json.writeValueAsString(outcome.receipt()));
        ToolProgress progress = progress(mapper.findTool(row.turnId(), row.callId()).orElseThrow());
        appendEvent(row.turnId(), "tool", progress);
        return progress;
    }

    private ToolProgress progress(ToolRow row) {
        return new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), row.state(), row.reason(),
                row.receipt() == null ? null : json.readTree(row.receipt()));
    }

    private List<ToolProgress> publicProgress(List<ToolRow> rows) {
        return rows.stream().filter(row -> !row.state().equals("PROPOSED")).map(this::progress).toList();
    }

    private static ToolProgress redacted(ToolRow row, String reason) {
        return new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), "SKIPPED", reason, null);
    }

    private String usage(Result result) {
        return result.usage() == null ? null : json.writeValueAsString(result.usage());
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
    public record Submission(UUID clientMessageId, String text, String provider, String model, UUID requiredToolResult) {}
    public record Receipt(UUID messageId, UUID turnId) {}
    public record Message(UUID id, UUID turnId, long sequence, String role, String text, Integer modelStep, UUID clientMessageId) {}
    public record History(Conversation conversation, List<Message> messages, List<Snapshot> turns, List<ToolProgress> tools) {}
    public record TurnView(Snapshot turn, List<Message> replies, List<ToolProgress> tools) {}
    public record Snapshot(UUID id, UUID conversationId, String provider, String model, String state, String reason, long cursor) {
        public boolean terminal() {
            return !state.equals("QUEUED") && !state.equals("RUNNING");
        }
    }
    public record Event(long sequence, String kind, JsonNode payload) {}
    public record Transition(String state, String reason) {}
    public record Progress(int step, List<UUID> messageIds) {}
    public record Delta(UUID messageId, long sequence, String text) {}
    public record Work(UUID turnId, UUID conversationId, String owner, Choice choice, Settings settings) {}
    public record Step(int number, long cutoff, List<Message> context, Message assistant, String messageIds,
                       List<Definition> definitions, long accessVersion, List<ToolProgress> facts,
                       Set<UUID> nativeReplies, Set<UUID> interruptedTurns) {}
    public record ToolProgress(UUID operationId, UUID turnId, int step, String tool, String state, String reason,
                               JsonNode receipt) {}
    public record Proposal(String id, String name, String fingerprint) {}
    public record Dispatch(ToolProgress progress, Tool tool) {}
    public record NativeUse(long accessVersion, boolean includesReceipt, List<UUID> operations) {}
}
