package com.linkmind.conversation.context;

import com.linkmind.account.AccountAccess;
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

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public record InputGuard(ConversationMapper mapper, ObjectMapper json, WorkAccess works, SessionAccess chats,
                         ConversationMemoryMapper dependencies, ChannelMapper channel, NoticeMapper notices, TurnJournal journal,
                         AccountAccess accounts) {
    public void recordReplyDependencies(UUID reply, Collection<UUID> messages, Step step) {
        String inputs = json.writeValueAsString(messages);
        String toolsUsed = json.writeValueAsString(step.operations());
        dependencies.recordBackground(reply, inputs, step.background().references(json));
        dependencies.markReply(reply, inputs, toolsUsed);
        dependencies.recordMaterial(reply, inputs, toolsUsed);
    }

    public boolean currentOperations(Turn work, Collection<UUID> operations) {
        return staleOperations(work, operations).isEmpty();
    }

    public Set<UUID> staleOperations(Turn work, Collection<UUID> operations) {
        return operations.isEmpty() ? Set.of() : dependencies.staleOperations(work.conversationId(), json.writeValueAsString(operations));
    }

    public boolean backgroundCurrent(Turn work, Step step) {
        return ownerIngressCurrent(work, step) && sourcesCurrent(work, step);
    }

    private boolean ownerIngressCurrent(Turn work, Step step) {
        boolean ownerIngress = step.audience().scope().ownerIngress();
        return ownerIngress == channel.ownerIngress(work.turnId()) && (!ownerIngress || channel.ownerTurnAllowed(work.turnId()));
    }

    private boolean sourcesCurrent(Turn work, Step step) {
        var scope = step.audience().scope();
        if ("WORKER".equals(scope.entry()) && !channel.readingCurrent(work.conversationId())) return false;
        if ("EXTERNAL".equals(scope.entry()) && !externalInputCurrent(work)) return false;
        return step.background().facts().isEmpty() || dependencies.backgroundCurrent(work.owner(), step.background().references(json));
    }

    public boolean callInputsCurrent(Turn work, Step step) {
        return scopeDenial(work, step, null) == null && materialsCurrent(work, step);
    }

    /** A batch can share its material snapshot. Each dispatch still checks the live scope. */
    public boolean materialsCurrent(Turn work, Step step) {
        return sourcesCurrent(work, step) && currentOperations(work, step.operations())
                && current(work, step.cutoff(), step.inputs().versions(), false);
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
        return toolDenial(work, step, row, stop, write, () -> materialsCurrent(work, step));
    }

    private String scopeDenial(Turn work, Step step, ToolRow tool) {
        if (!accounts.active(work.owner())) return "TOOL_ACCESS_CHANGED";
        if (!ownerIngressCurrent(work, step)) return "EXTERNAL_ACCESS_CHANGED";
        if (!mapper.isRunning(work.turnId())) return "CANCELLED_BY_USER";
        if (tool != null && mapper.steerThrough(work.turnId()) > step.cutoff()) return "NEW_INPUT";
        if (mapper.toolAccess(work.conversationId()).version() != step.accessVersion()
                || tool != null && tool.accessVersion() != step.accessVersion()) return "TOOL_ACCESS_CHANGED";
        if (!chats.available(work.conversationId())) return "MATERIAL_UNAVAILABLE";
        if ("WORKER".equals(step.audience().scope().entry()) && works.worker(work.conversationId())
                .filter(item -> "ACTIVE".equals(item.state()) && validGrant(item) && chats.available(item.mainId()))
                .isEmpty()) return "WORK_ACCESS_CHANGED";
        return null;
    }

    public String toolDenial(Turn work, Step step, ToolRow row, String stop, boolean write,
                      java.util.function.BooleanSupplier materialCurrent) {
        if (stop != null) return stop;
        String denial = scopeDenial(work, step, row);
        if (denial != null) return denial;
        if (!materialCurrent.getAsBoolean()) return "MATERIAL_UNAVAILABLE";
        if (write && mapper.hasUnseenInput(work.conversationId(), work.turnId(), step.number())) return "NEW_INPUT";
        if (row.definitionVersion() == null || step.definitions().stream().noneMatch(def -> def.name().equals(row.tool()) && def.version() == row.definitionVersion())) return "TOOL_NOT_DECLARED";
        return null;
    }

    public boolean validGrant(WorkAccess.Item work) {
        return mapper.toolAccess(work.mainId()).version() == work.grantVersion();
    }

    public boolean externalInputCurrent(Turn work) {
        if (!notices.internal(work.turnId()))
            return channel.turn(work.turnId()).map(channel::mayReply).orElse(false);
        return notices.running(work.turnId()).filter(n -> n.target().equals(work.conversationId())
                && notices.current(n.id(),n.version())
                && (!channel.ownerIngress(n.sourceTurn()) || channel.ownerTurnAllowed(n.sourceTurn()))).isPresent();
    }
}
