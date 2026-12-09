package com.linkmind.conversation;

import com.linkmind.action.RoomTools;
import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.action.RoomTools.Tool;
import com.linkmind.conversation.ConversationMapper.ExistingMessage;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper.SummaryRow;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelClient.Result;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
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
    public static final String SOURCE_TOOL = "read_conversation_source";
    private final Tool source;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final ModelCatalog models;
    private final RoomTools tools;
    private final int replaySeconds;
    private final int leaseSeconds;
    private final RuntimeSettings runtime;

    public ConversationStore(ConversationMapper mapper, ObjectMapper json, ModelCatalog models, RoomTools tools,
                             RuntimeSettings runtime, @Value("${linkmind.events.replay-seconds}") int replaySeconds,
                             @Value("${linkmind.runtime.lease-seconds}") int leaseSeconds) {
        if (replaySeconds < 1 || leaseSeconds < 3) {
            throw new IllegalArgumentException("Invalid LINKMIND_EVENT_REPLAY_SECONDS or LINKMIND_WORKER_LEASE_SECONDS");
        }
        this.replaySeconds = replaySeconds;
        this.leaseSeconds = leaseSeconds;
        this.runtime = runtime;
        this.mapper = mapper;
        this.json = json;
        this.source = new Tool(new Definition(SOURCE_TOOL,
                "Read one authorized original message referenced by the historical summary. "
                + "Use the exact short reference shown in the summary, such as S12. Use for exact wording and citations.",
                json.readTree("""
                    {"type":"object","properties":{"messageId":{"type":"string","description":"Exact message_ref from the summary, such as S12"}},
                     "required":["messageId"],"additionalProperties":false}
                    """), 1), false);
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

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Event> events(String owner, UUID turnId, long after) {
        checkCursor(ownedTurn(owner, turnId), after);
        return mapper.listEvents(turnId, after).stream()
                .map(row -> new Event(row.sequence(), row.kind(), json.readTree(row.payload())))
                .toList();
    }

    public void checkCursor(Snapshot turn, long after) {
        if (after < 0 || after > turn.cursor()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事件游标无效");
        }
        if (after < turn.eventsPrunedThrough()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事件已清理，请重新读取对话");
        }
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

        if (input.requiredToolResult() != null && !mapper.ownsToolResult(id, input.requiredToolResult())) {
            throw notFound();
        }
        long sequence = mapper.nextMessageSequence(id);
        // Consider only the latest unfinished turn so a new message cannot jump ahead of a queued turn.
        UUID turnId = mapper.findPendingTail(id)
                .filter(turn -> turn.provider().equals(choice.provider()) && turn.model().equals(choice.model()))
                .map(Snapshot::id).orElseGet(() -> createTurn(conversation, sequence, choice,
                        runtime.snapshot(owner, choice, models.settings(choice))));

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
    public Snapshot cancel(String owner, UUID turnId, Long renderedThrough) {
        Snapshot turn = ownedTurn(owner, turnId);
        ownedConversation(owner, turn.conversationId(), true);
        turn = ownedTurn(owner, turnId);
        if (!turn.terminal()) {
            String reason = turn.state().equals("QUEUED") ? "CANCELLED_QUEUED" : "CANCELLED_BY_USER";
            if (renderedThrough != null) {
                checkCursor(turn, renderedThrough);
                if (turn.state().equals("RUNNING")) {
                    mapper.truncateReplies(turnId, renderedThrough);
                }
            }
            mapper.cancelUnfinishedCalls(turnId, reason);
            skipUnstarted(turnId, reason);
            endTurn(turnId, "CANCELLED", reason);
        }
        return ownedTurn(owner, turnId);
    }

    @Transactional
    public Optional<Work> claim(Set<String> owners, UUID worker) {
        Optional<UUID> conversationId = mapper.lockNextQueuedConversation(owners);
        if (conversationId.isEmpty()) {
            return Optional.empty();
        }
        UUID id = conversationId.get();
        // Recheck in a new statement after taking the same conversation lock used by submit and cancel.
        Optional<Work> work = mapper.claimNextTurn(id, worker, leaseSeconds).map(turn -> new Work(turn.id(), id,
                turn.owner(), new Choice(turn.provider(), turn.model()), json.readValue(turn.configuration(), Settings.class), turn.resumedFrom()));
        work.ifPresent(item -> appendEvent(item.turnId(), "state", new Transition("RUNNING", null)));
        return work;
    }

    @Transactional
    public UUID recover(String owner, UUID source, UUID operation) {
        if (operation == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少恢复操作标识");
        }
        Snapshot previous = ownedTurn(owner, source);
        Conversation conversation = ownedConversation(owner, previous.conversationId(), true);
        previous = ownedTurn(owner, source);
        if (mapper.findRecoveryOperation(conversation.id(), operation).filter(id -> !id.equals(source)).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该恢复标识已使用");
        }
        Optional<UUID> existing = mapper.findRecovery(source);
        if (existing.isPresent()) {
            mapper.saveRecoveryOperation(conversation.id(), operation, source, existing.get());
            return existing.get();
        }
        if (!previous.state().equals("INTERRUPTED")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "本轮不处于可恢复的中断状态");
        }
        Choice choice = new Choice(previous.provider(), previous.model());
        long sequence = mapper.nextMessageSequence(conversation.id());
        UUID resumed = createTurn(conversation, sequence, choice, runtime.snapshot(owner, choice, models.settings(choice)));
        mapper.setRecovery(resumed, source);
        mapper.saveRecoveryOperation(conversation.id(), operation, source, resumed);
        return resumed;
    }

    public boolean renew(Work work, UUID worker) {
        return mapper.renewWorker(work.turnId(), worker, leaseSeconds).filter(turn -> !turn.terminal()).isPresent();
    }

    public void release(Work work, UUID worker) {
        mapper.releaseWorker(work.turnId(), worker);
    }

    @Transactional
    public boolean interruptOrphan(Set<String> owners) {
        var candidate = mapper.lockOrphan(owners);
        if (candidate.isEmpty()) {
            return false;
        }
        var orphan = candidate.get();
        if (orphan.state().equals("RUNNING")) {
            mapper.cancelUnfinishedCalls(orphan.id(), "WORKER_INTERRUPTED");
            skipUnstarted(orphan.id(), "WORKER_INTERRUPTED");
            endTurn(orphan.id(), "INTERRUPTED", "WORKER_INTERRUPTED");
        }
        markMissingReceipts(orphan.id());
        mapper.clearOrphan(orphan.id());
        return true;
    }

    @Transactional
    public int pruneEvents(UUID scope) {
        return mapper.lockExpiredEvents(scope).map(id -> mapper.pruneEvents(id, 500)).orElse(0);
    }

    public int initializeRetention() {
        return mapper.initializeRetention(replaySeconds);
    }

    @Transactional
    public Optional<Step> prepare(Work work, Map<UUID, NativeUse> nativeUses) {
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
            if (use != null && use.accessVersion() == access.version()) {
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

        long replySequence = mapper.nextMessageSequence(work.conversationId());
        Message assistant = mapper.insertMessage(UUID.randomUUID(), work.conversationId(), work.turnId(),
                replySequence, "assistant", null, "");
        return Optional.of(new Step(0, 0, cutoff, context, assistant, "[]", definitions, access.version(), facts,
                Set.copyOf(nativeReplies), Set.copyOf(mapper.listInterruptedTurns(work.conversationId())), List.copyOf(usedOperations), Set.of()));
    }

    @Transactional
    public Optional<Step> startRequest(Work work, Step step, String purpose, List<UUID> ids, List<UUID> sourceIds,
                                       UUID summary, int tokens, List<Definition> definitions, int decision) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) return Optional.empty();
        if (mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) return Optional.empty();
        if (!sourceIds.isEmpty()) {
            Set<UUID> covered = Set.copyOf(sourceIds);
            var planned = step.context().stream().filter(message -> covered.contains(message.id())).toList();
            var current = mapper.listModelContext(work.conversationId(), work.turnId(), step.cutoff()).stream()
                    .filter(message -> covered.contains(message.id())).toList();
            if (!current.equals(planned)) return Optional.empty();
        }
        int number = mapper.nextCallSequence(work.turnId());
        String savedIds = json.writeValueAsString(ids);
        boolean summarizing = purpose.equals("SUMMARY");
        mapper.insertModelCall(work.turnId(), number, purpose, step.cutoff(), savedIds,
                summarizing ? null : step.assistant().id(), json.writeValueAsString(definitions),
                json.writeValueAsString(summarizing ? List.of() : step.operations()));
        mapper.recordCallInput(work.turnId(), number, savedIds, json.writeValueAsString(sourceIds), summary, tokens);
        return Optional.of(new Step(number, decision, step.cutoff(), step.context(), step.assistant(), savedIds,
                definitions, step.accessVersion(), step.facts(), step.nativeReplies(), step.interruptedTurns(),
                step.operations(), Set.copyOf(sourceIds)));
    }

    @Transactional
    public void account(Work work, Step call, Result result, BigDecimal cost) {
        lock(work.conversationId());
        mapper.recordCost(work.turnId(), call.number(), cost);
        mapper.recordUsage(work.turnId(), call.number(), usage(result));
    }

    @Transactional
    public void closeRequest(Work work, Step call, Result result) {
        lock(work.conversationId());
        mapper.finishOpenCall(work.turnId(), call.number(), result.reason(), usage(result));
    }

    public List<SummaryRow> summaries(Work work, Step step) {
        return mapper.listSummaries(work.conversationId(), step.cutoff());
    }

    @Transactional
    public boolean publishSummary(Work work, Step step, SummaryRow row, List<Message> sources) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) {
            return false;
        }
        var current = mapper.listModelContext(work.conversationId(), work.turnId(), step.cutoff()).stream()
                .filter(message -> !message.text().isEmpty()).limit(sources.size()).toList();
        if (!current.equals(sources)) return false;
        mapper.insertSummary(row);
        return true;
    }

    public Definition sourceTool() {
        return source.definition();
    }

    public static String messageReference(Message message) {
        return "S" + message.sequence();
    }

    public Optional<UUID> resolveSource(Step step, String reference) {
        if (reference == null || reference.length() > 36) return Optional.empty();
        var matches = step.context().stream().filter(message -> step.sourceIds().contains(message.id()))
                .filter(message -> messageReference(message).equals(reference)
                        || message.id().toString().equalsIgnoreCase(reference)
                        || (reference.length() == 8 && message.id().toString().regionMatches(true, 0, reference, 0, 8)))
                .limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst().id()) : Optional.empty();
    }

    @Transactional
    public ToolProgress readSource(Work work, Step step, String callId, UUID messageId) {
        lock(work.conversationId());
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        if (mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) {
            return settle(row, new Outcome("SKIPPED", "TOOL_ACCESS_CHANGED", null));
        }
        var original = mapper.listModelContext(work.conversationId(), work.turnId(), step.cutoff()).stream()
                .filter(message -> step.sourceIds().contains(message.id()) && message.id().equals(messageId)).findFirst();
        if (original.isEmpty()) return settle(row, new Outcome("FAILED", "MATERIAL_UNAVAILABLE", null));
        Message message = original.get();
        var receipt = json.createObjectNode().put("messageId", message.id().toString())
                .put("role", message.role()).put("text", message.text());
        return settle(row, new Outcome("SUCCEEDED", null, receipt));
    }

    @Transactional
    public boolean acceptSummary(Work work, Step step) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) {
            return false;
        }
        mapper.markCallAccepted(work.turnId(), step.number());
        return true;
    }

    @Transactional
    public boolean accepted(Work work, Step step) {
        lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return false;
        }
        mapper.markCallAccepted(work.turnId(), step.number());
        List<UUID> consumed = mapper.markUserMessagesConsumed(work.turnId(), step.decision(), step.messageIds());
        appendEvent(work.turnId(), "accepted", new Progress(step.decision(), consumed));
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
        boolean sourceRead = SOURCE_TOOL.equals(row.tool());
        if (!row.state().equals("PROPOSED")) {
            // The same provider call ID can't dispatch again. A new grant can't expose an old receipt.
            if ((!access.allowed() && !sourceRead) || row.accessVersion() != access.version()) {
                return new Dispatch(redacted(row, "TOOL_ACCESS_CHANGED"), null);
            }
            return new Dispatch(progress(row), null);
        }
        Tool tool = sourceRead ? source : tools.available(work.owner()).stream().filter(item -> item.definition().name().equals(row.tool()))
                .findFirst().orElse(null);
        String skipped = null;
        if (!mapper.isRunning(work.turnId())) {
            skipped = "CANCELLED_BY_USER";
        } else if (budgetStop != null) {
            skipped = budgetStop;
        } else if ((!access.allowed() && !sourceRead) || row.accessVersion() != access.version()) {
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
        markMissingReceipts(work.turnId());
    }

    private void markMissingReceipts(UUID turnId) {
        for (ToolRow row : mapper.listTurnTools(turnId)) {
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
        mapper.endTurn(turnId, state, reason, replaySeconds);
        appendEvent(turnId, "terminal", new Transition(state, reason));
    }

    private void appendEvent(UUID turnId, String kind, Object payload) {
        long sequence = mapper.nextEventSequence(turnId, replaySeconds);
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
    public record Snapshot(UUID id, UUID conversationId, String provider, String model, String state, String reason, long cursor, long eventsPrunedThrough, UUID resumedFrom) {
        public boolean terminal() {
            return !state.equals("QUEUED") && !state.equals("RUNNING");
        }
    }
    public record Event(long sequence, String kind, JsonNode payload) {}
    public record Transition(String state, String reason) {}
    public record Progress(int step, List<UUID> messageIds) {}
    public record Delta(UUID messageId, long sequence, String text) {}
    public record Work(UUID turnId, UUID conversationId, String owner, Choice choice, Settings settings, UUID resumedFrom) {}
    public record Step(int number, int decision, long cutoff, List<Message> context, Message assistant, String messageIds,
                       List<Definition> definitions, long accessVersion, List<ToolProgress> facts,
                       Set<UUID> nativeReplies, Set<UUID> interruptedTurns, List<UUID> operations, Set<UUID> sourceIds) {}
    public record ToolProgress(UUID operationId, UUID turnId, int step, String tool, String state, String reason,
                               JsonNode receipt) {}
    public record Proposal(String id, String name, String fingerprint) {}
    public record Dispatch(ToolProgress progress, Tool tool) {}
    public record NativeUse(long accessVersion, boolean includesReceipt, List<UUID> operations) {}
}
