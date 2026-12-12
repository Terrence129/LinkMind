package com.linkmind.conversation.context;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.memory.ConversationMemoryMapper;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.SessionAccess;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

@Service
public record InputGuard(ConversationMapper mapper, ObjectMapper json, WorkAccess works, SessionAccess chats,
                         ConversationMemoryMapper dependencies, ChannelMapper channel, NoticeMapper notices, TurnJournal journal) {
    public void recordReplyDependencies(UUID reply, java.util.Collection<UUID> messages, Step step) {
        String inputs = json.writeValueAsString(messages);
        String toolsUsed = json.writeValueAsString(step.operations());
        dependencies.recordBackground(reply, inputs, step.background().references(json));
        dependencies.markReply(reply, inputs, toolsUsed);
        dependencies.recordMaterial(reply, inputs, toolsUsed);
    }

    public boolean currentOperations(Turn work, java.util.Collection<UUID> operations) {
        return operations.isEmpty() || dependencies.currentOperations(work.conversationId(), json.writeValueAsString(operations));
    }

    public boolean backgroundCurrent(Turn work, Step step) {
        var scope = step.audience().scope();
        if ("WORKER".equals(scope.entry()) && !channel.readingCurrent(work.conversationId())) return false;
        if (scope.ownerIngress() != channel.ownerIngress(work.turnId())) return false;
        if (scope.ownerIngress() && !channel.ownerTurnAllowed(work.turnId())) return false;
        if ("EXTERNAL".equals(scope.entry()) && !externalInputCurrent(work)) return false;
        return step.background().facts().isEmpty() || dependencies.backgroundCurrent(work.owner(), step.background().references(json));
    }

    public boolean callInputsCurrent(Turn work, Step step) {
        if (!backgroundCurrent(work, step) || mapper.toolAccess(work.conversationId()).version() != step.accessVersion())
            return false;
        if (!currentOperations(work, step.operations())) return false;
        return current(work, step.cutoff(), step.inputs().versions(), false);
    }

    private record Version(UUID id, UUID turn, long seq, String role, String revision) {}

    public String versions(List<Message> messages) {
        return json.writeValueAsString(messages.stream()
                .map(m -> new Version(m.id(), m.turnId(), m.sequence(), m.role(), m.revision())).toList());
    }

    public boolean current(Turn turn, long cutoff, String versions, boolean prefix) {
        return "[]".equals(versions) || mapper.inputsCurrent(turn.conversationId(), turn.turnId(), cutoff, versions, prefix);
    }

    /** Resource locks (if needed) precede the main conversation, then its worker. */
    public void lockToolScope(Turn work) {
        works.worker(work.conversationId()).ifPresent(item -> journal.lock(item.mainId()));
        journal.lock(work.conversationId());
    }

    public String toolDenial(Turn work, Step step, ToolRow row, String stop, boolean write) {
        return toolDenial(work, step, row, stop, write, () -> callInputsCurrent(work, step));
    }

    private boolean channelOwnerAccessCurrent(Turn work) {
        return !channel.ownerIngress(work.turnId()) || channel.ownerTurnAllowed(work.turnId());
    }

    public String toolDenial(Turn work, Step step, ToolRow row, String stop, boolean write,
                      java.util.function.BooleanSupplier materialCurrent) {
        if (stop != null) return stop;
        if (!channelOwnerAccessCurrent(work)) return "EXTERNAL_ACCESS_CHANGED";
        if (!mapper.isRunning(work.turnId())) return "CANCELLED_BY_USER";
        if (mapper.steerThrough(work.turnId()) > step.cutoff()) return "NEW_INPUT";
        if (row.accessVersion() != mapper.toolAccess(work.conversationId()).version()) return "TOOL_ACCESS_CHANGED";
        if (!chats.available(work.conversationId()) || !materialCurrent.getAsBoolean()) return "MATERIAL_UNAVAILABLE";
        if (works.worker(work.conversationId()).filter(item -> item.closed() || !validGrant(item)).isPresent()) return "WORK_ACCESS_CHANGED";
        if (write && mapper.hasUnseenInput(work.conversationId(), work.turnId(), step.number())) return "NEW_INPUT";
        if (row.definitionVersion() == null || step.definitions().stream().noneMatch(def -> def.name().equals(row.tool()) && def.version() == row.definitionVersion())) return "TOOL_NOT_DECLARED";
        return null;
    }

    public boolean validGrant(WorkAccess.Item work) {
        return mapper.toolAccess(work.mainId()).version() == work.grantVersion();
    }

    public boolean externalInputCurrent(Turn work) {
        if (!notices.internal(work.turnId()))
            return channel.turn(work.turnId()).map(row -> channel.replyAllowed(row.id())).orElse(false);
        return notices.running(work.turnId()).filter(n -> n.target().equals(work.conversationId())
                && notices.current(n.id(),n.version())
                && (!channel.ownerIngress(n.sourceTurn()) || channel.ownerTurnAllowed(n.sourceTurn()))).isPresent();
    }
}
