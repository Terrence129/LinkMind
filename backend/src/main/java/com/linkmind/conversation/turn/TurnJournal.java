package com.linkmind.conversation.turn;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn.Transition;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public record TurnJournal(ConversationMapper mapper, ObjectMapper json, com.linkmind.channel.ChannelMapper channel,
                          RuntimeSettings runtime, @Value("${linkmind.events.replay-seconds}") int replaySeconds,
                          List<ProtectedTool> protectedTools, ApplicationEventPublisher events) {
    @Autowired
    public TurnJournal {
        if (replaySeconds < 1) throw new IllegalArgumentException("Invalid events.replay-seconds");
        protectedTools = List.copyOf(protectedTools);
        if (protectedTools.stream().map(ProtectedTool::name).distinct().count() != protectedTools.size())
            throw new IllegalArgumentException("Duplicate protected tool declaration");
    }

    public TurnJournal(ConversationMapper mapper, ObjectMapper json, com.linkmind.channel.ChannelMapper channel,
                       RuntimeSettings runtime, int replaySeconds) {
        this(mapper, json, channel, runtime, replaySeconds, List.of());
    }

    public TurnJournal(ConversationMapper mapper, ObjectMapper json, com.linkmind.channel.ChannelMapper channel,
                       RuntimeSettings runtime, int replaySeconds, List<ProtectedTool> protectedTools) {
        this(mapper, json, channel, runtime, replaySeconds, protectedTools, event -> {});
    }

    /** Local hint with no conversation, owner or input data. Recovery always reads the durable queue. */
    public enum Queued { TURN }

    /** Register alongside a result provider. Its payload belongs in the authorized projection only.
     * The generic journal and the in-flight continuation can see status and static reason codes. */
    public record ProtectedTool(String name, Set<String> reasons) {
        public ProtectedTool(String name) { this(name, Set.of()); }
        public ProtectedTool {
            if (name == null || name.isBlank()) throw new IllegalArgumentException("Missing tool name");
            reasons = Set.copyOf(reasons);
        }

        private static String state(String value) {
            return switch (value) {
                case "SUCCEEDED", "SKIPPED", "FAILED" -> value;
                case null, default -> "UNKNOWN";
            };
        }

        private String reason(String code) {
            if (code == null || reasons.contains(code)) return code;
            return switch (code) {
                case "TOOL_ACCESS_CHANGED", "TOOL_ARGUMENTS", "TOOL_NOT_DECLARED", "TOOL_CALL_CONFLICT",
                     "TOOL_ALREADY_DISPATCHED", "TOOL_RECEIPT_MISSING", "TOOL_READ_LIMIT", "DUPLICATE_READ",
                     "EXTERNAL_ACCESS_CHANGED", "NEW_INPUT", "CANCELLED_BY_USER", "REQUIRES_SOLE_CALL",
                     "TURN_TIMEOUT", "TURN_COST_LIMIT", "TURN_STEP_LIMIT", "TURN_USAGE_UNKNOWN" -> code;
                default -> "MATERIAL_UNAVAILABLE";
            };
        }
    }

    private ProtectedTool protection(String name) {
        for (var tool : protectedTools) if (tool.name().equals(name)) return tool;
        return null;
    }

    public boolean protects(String name) {
        return protection(name) != null;
    }

    public ToolProgress publicProgress(ToolProgress progress) {
        var policy = protection(progress.tool());
        if (policy == null) return progress;
        var state = "DISPATCHED".equals(progress.state()) ? progress.state() : ProtectedTool.state(progress.state());
        return new ToolProgress(progress.operationId(), progress.turnId(), progress.step(), progress.tool(),
                state, policy.reason(progress.reason()), null);
    }

    public Snapshot ownedTurn(String owner, UUID turnId) {
        return mapper.findOwnedTurn(owner, turnId).orElseThrow(TurnJournal::notFound);
    }

    public void checkCursor(Snapshot turn, long after) {
        if (after < 0 || after > turn.cursor()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "事件游标无效");
        }
        if (after < turn.eventsPrunedThrough()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "事件已清理，请重新读取对话");
        }
    }

    public long steerThrough(UUID turnId) {
        return mapper.steerThrough(turnId);
    }

    public Set<UUID> identifiers(String document) {
        var ids = new HashSet<UUID>();
        if (document != null) json.readTree(document).forEach(id -> ids.add(UUID.fromString(id.asString())));
        return ids;
    }

    void markMissingReceipts(UUID turnId) {
        mapper.settlePending(turnId, "DISPATCHED", "UNKNOWN", "TOOL_RECEIPT_MISSING", replaySeconds);
    }

    public void skipUnstarted(UUID turnId, String reason) {
        mapper.settlePending(turnId, "PROPOSED", "SKIPPED", reason, replaySeconds);
    }

    public ToolProgress settle(ToolRow row, Outcome outcome) {
        if (!row.state().equals("PROPOSED") && !row.state().equals("DISPATCHED")) {
            return progress(row);
        }
        var policy = protection(row.tool());
        var settled = mapper.settleTool(row.operationId(), policy == null ? outcome.state() : ProtectedTool.state(outcome.state()),
                policy == null ? outcome.reason() : policy.reason(outcome.reason()),
                policy != null || outcome.receipt() == null ? null : json.writeValueAsString(outcome.receipt()));
        ToolProgress progress = progress(settled.or(() -> mapper.findTool(row.turnId(), row.callId())).orElseThrow());
        if (settled.isPresent()) appendEvent(row.turnId(), "tool", progress);
        return progress;
    }

    public ToolProgress progress(ToolRow row) {
        var policy = protection(row.tool());
        return new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), row.state(),
                policy == null ? row.reason() : policy.reason(row.reason()),
                policy != null || row.receipt() == null ? null : json.readTree(row.receipt()));
    }

    public static ToolProgress redacted(ToolRow row, String reason) {
        return new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), "SKIPPED", reason, null);
    }

    public UUID createTurn(UUID session, String entry, long sequence, Choice choice, Settings settings) {
        return createTurn(session, entry, sequence, choice, settings, null);
    }

    public UUID createTurn(UUID session, String entry, long sequence, Choice choice, Settings settings, Turn.WebSearch webSearch) {
        UUID id = UUID.randomUUID();
        mapper.insertTurn(id, session, entry, sequence, choice.provider(), choice.model(),
                json.writeValueAsString(runtime.bounded(entry, settings)), webSearch);
        events.publishEvent(Queued.TURN);
        return id;
    }

    public Session ownedConversation(String owner, UUID id, boolean lock) {
        return mapper.findOwnedConversation(owner, id, lock).orElseThrow(TurnJournal::notFound);
    }

    public void lock(UUID id) {
        mapper.lockConversation(id).orElseThrow(TurnJournal::notFound);
    }

    public void endTurn(UUID turnId, String state, String reason) {
        mapper.endTurn(turnId, state, reason, replaySeconds);
        appendEvent(turnId, "terminal", new Transition(state, reason));
        if (("FAILED".equals(state) || "INTERRUPTED".equals(state)) && channel.ownerIngress(turnId)) {
            String notice = com.linkmind.channel.OwnerFailure.describe(reason,channel.toolStatuses(turnId));
            if (notice!=null) channel.queueFailure(turnId,notice);
        }
    }

    public void appendEvent(UUID turnId, String kind, Object payload) {
        if ("tool".equals(kind)) {
            if (!(payload instanceof ToolProgress progress) || !turnId.equals(progress.turnId()))
                throw new IllegalArgumentException("Invalid tool event");
            payload = publicProgress(progress);
        }
        mapper.insertEvent(turnId, replaySeconds, kind, json.writeValueAsString(payload));
    }

    public static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该会话或轮次");
    }

    public void cancelLocked(Snapshot turn, Long renderedThrough) {
        cancelLocked(turn, renderedThrough, turn.state().equals("QUEUED") ? "CANCELLED_QUEUED" : "CANCELLED_BY_USER");
    }

    public void cancelLocked(Snapshot turn, Long renderedThrough, String reason) {
        if (turn.terminal()) return;
        UUID turnId = turn.id();
        if (renderedThrough != null) {
            checkCursor(turn, renderedThrough);
            if (turn.state().equals("RUNNING")) mapper.truncateReplies(turnId, renderedThrough);
        }
        abort(turnId, "CANCELLED", reason);
    }

    void abort(UUID id, String state, String reason) {
        mapper.cancelUnfinishedCalls(id, reason);
        skipUnstarted(id, reason);
        endTurn(id, state, reason);
    }
}
