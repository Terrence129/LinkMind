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
import com.linkmind.model.ModelClient.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

@Service
public record TurnJournal(ConversationMapper mapper, ObjectMapper json, com.linkmind.channel.ChannelMapper channel,
                          RuntimeSettings runtime, @Value("${linkmind.events.replay-seconds}") int replaySeconds) {
    public TurnJournal {
        if (replaySeconds < 1) throw new IllegalArgumentException("Invalid events.replay-seconds");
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
        for (ToolRow row : mapper.listTurnTools(turnId)) {
            if ("DISPATCHED".equals(row.state())) {
                settle(row, new Outcome("UNKNOWN", "TOOL_RECEIPT_MISSING", null));
            }
        }
    }

    public void skipUnstarted(UUID turnId, String reason) {
        for (ToolRow row : mapper.listTurnTools(turnId)) {
            if ("PROPOSED".equals(row.state())) {
                settle(row, new Outcome("SKIPPED", reason, null));
            }
        }
    }

    public ToolProgress settle(ToolRow row, Outcome outcome) {
        if (!row.state().equals("PROPOSED") && !row.state().equals("DISPATCHED")) {
            return progress(row);
        }
        var settled = mapper.settleTool(row.operationId(), outcome.state(), outcome.reason(),
                outcome.receipt() == null ? null : json.writeValueAsString(outcome.receipt()));
        ToolProgress progress = progress(settled.or(() -> mapper.findTool(row.turnId(), row.callId())).orElseThrow());
        appendEvent(row.turnId(), "tool", progress);
        return progress;
    }

    public ToolProgress progress(ToolRow row) {
        return new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), row.state(), row.reason(),
                row.receipt() == null ? null : json.readTree(row.receipt()));
    }

    public static ToolProgress redacted(ToolRow row, String reason) {
        return new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), "SKIPPED", reason, null);
    }

    String usage(Result result) {
        return result.usage() == null ? null : json.writeValueAsString(result.usage());
    }

    public UUID createTurn(UUID session, String entry, long sequence, Choice choice, Settings settings) {
        return createTurn(session, entry, sequence, choice, settings, null);
    }

    public UUID createTurn(UUID session, String entry, long sequence, Choice choice, Settings settings, Turn.WebSearch webSearch) {
        UUID id = UUID.randomUUID();
        mapper.insertTurn(id, session, entry, sequence, choice.provider(), choice.model(),
                json.writeValueAsString(runtime.bounded(entry, settings)), webSearch);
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
            String notice = com.linkmind.channel.OwnerFailure.describe(reason,mapper.listTurnTools(turnId));
            if (notice!=null) channel.queueFailure(turnId,notice);
        }
    }

    public void appendEvent(UUID turnId, String kind, Object payload) {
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
