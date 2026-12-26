package com.linkmind.conversation.context;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper.TurnAccess;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.memory.ConversationMemoryMapper;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.model.ModelFailure;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public record InputGuard(ConversationMapper mapper, ObjectMapper json, WorkAccess works, OriginMapper origins,
                         ConversationMemoryMapper dependencies, ChannelMapper channel, NoticeMapper notices, TurnJournal journal,
                         AccountAccess accounts, List<Materials> materials) {
    /** Provider-owned source references may expire independently of the conversation's grant. */
    public interface Materials {
        default Set<UUID> stale(Turn work, Collection<UUID> operations) { return Set.of(); }
        default boolean workerCurrent(Turn work) { return true; }
        /** Empty means another adapter owns the turn. Local room replies have no tool authority. */
        default java.util.Optional<Boolean> externalCurrent(Turn work) { return java.util.Optional.empty(); }
    }

    @Autowired
    public InputGuard { materials = List.copyOf(materials); }

    public InputGuard(ConversationMapper mapper, ObjectMapper json, WorkAccess works, OriginMapper origins,
                      ConversationMemoryMapper dependencies, ChannelMapper channel, NoticeMapper notices, TurnJournal journal,
                      AccountAccess accounts) {
        this(mapper,json,works,origins,dependencies,channel,notices,journal,accounts,List.of());
    }

    public void recordReplyDependencies(UUID reply, Collection<UUID> messages, Step step) {
        String inputs = json.writeValueAsString(messages);
        String toolsUsed = json.writeValueAsString(step.operations());
        dependencies.recordBackground(reply, inputs, step.background().references(json));
        dependencies.markReply(reply, inputs, toolsUsed);
    }

    public boolean currentOperations(Turn work, Collection<UUID> operations) {
        return staleOperations(work, operations).isEmpty();
    }

    public Set<UUID> staleOperations(Turn work, Collection<UUID> operations) {
        if (operations.isEmpty()) return Set.of();
        var stale = new java.util.HashSet<>(dependencies.staleOperations(work.conversationId(),json.writeValueAsString(operations)));
        for (var provider : materials) stale.addAll(provider.stale(work,operations));
        return stale;
    }

    private boolean sourcesCurrent(Turn work, Step step) {
        var scope = step.audience().scope();
        if ("WORKER".equals(scope.entry()) && (!channel.readingCurrent(work.conversationId())
                || materials.stream().anyMatch(provider -> !provider.workerCurrent(work)))) return false;
        if ("EXTERNAL".equals(scope.entry()) && !externalInputCurrent(work)) return false;
        return step.background().facts().isEmpty() || dependencies.backgroundCurrent(work.owner(), step.background().references(json));
    }

    public boolean callInputsCurrent(Turn work, Step step) {
        return callInputsCurrent(work, step, mapper.turnAccess(work));
    }

    /** Superseded model requests must stop before sending, including on another worker. */
    public boolean modelInputsCurrent(Turn work, Step step) {
        var live = mapper.turnAccess(work);
        if (live != null && live.cursor() != null && live.cursor() > step.cutoff()) throw new ModelFailure("STEERED");
        return callInputsCurrent(work, step, live);
    }

    private boolean callInputsCurrent(Turn work, Step step, TurnAccess live) {
        return scopeDenial(work, step, live, null) == null && materialsCurrent(work, step);
    }

    /** A batch can share its material snapshot. Each dispatch still checks the live scope. */
    public boolean materialsCurrent(Turn work, Step step) {
        return materialsCurrent(work, step, step.inputs());
    }

    private boolean materialsCurrent(Turn work, Step step, Turn.Inputs inputs) {
        return sourcesCurrent(work, step) && currentOperations(work, step.operations())
                && current(work, step.cutoff(), inputs.versions(), false);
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
        String entry=works.entry(work.conversationId());
        if ("EXTERNAL".equals(entry)) origins.lock(work.owner());
        if ("WORKER".equals(entry)) works.worker(work.conversationId()).ifPresent(item -> {
            journal.lock(item.mainId());
            if (!item.originConversationId().equals(item.mainId())) journal.lock(item.originConversationId());
        });
        journal.lock(work.conversationId());
    }

    public String toolDenial(Turn work, Step step, ToolRow row, String stop, boolean write) {
        return toolDenial(work, step, row, stop, write, () -> materialsCurrent(work, step));
    }

    private String scopeDenial(Turn work, Step step, TurnAccess live, ToolRow tool) {
        if (live == null || !accounts.active(work.owner())) return "TOOL_ACCESS_CHANGED";
        var scope = step.audience().scope();
        if (!scope.entry().equals(live.entry()) || live.ownerIngress() != scope.ownerIngress()
                || live.ownerIngress() && !channel.ownerTurnAllowed(work.turnId())) return "EXTERNAL_ACCESS_CHANGED";
        if (live.cursor() == null) return "CANCELLED_BY_USER";
        if (tool != null && live.cursor() > step.cutoff()) return "NEW_INPUT";
        if (live.version() != step.accessVersion() || tool != null && tool.accessVersion() != step.accessVersion())
            return "TOOL_ACCESS_CHANGED";
        if (!live.available()) return "MATERIAL_UNAVAILABLE";
        if ((!"CHAT".equals(live.entry()) || live.ownerIngress()) && !origins.current(work.owner(),work.turnId()))
            return "ASSISTANT_ACCESS_CHANGED";
        if ("WORKER".equals(live.entry())) {
            if (works.worker(work.conversationId()).filter(item -> "ACTIVE".equals(item.state())
                    && !item.observation() && validGrant(item) && !works.pendingOrigin(item.originConversationId()))
                    .isEmpty()) return "WORK_ACCESS_CHANGED";
            return triggerDenial(work.turnId());
        }
        return null;
    }

    String triggerDenial(UUID turn) {
        if (works.currentTrigger(turn)) return null;
        return works.missedTrigger(turn) ? "WORK_TRIGGER_MISSED" : "WORK_ACCESS_CHANGED";
    }

    public boolean admit(Turn work, Step step, Turn.Inputs inputs, boolean retry) {
        lockToolScope(work);
        var live = mapper.turnAccess(work);
        return scopeDenial(work, step, live, null) == null
                && (!retry || live.cursor() <= step.cutoff() && !mapper.hasPendingNativeSteer(work.turnId()))
                && materialsCurrent(work, step, inputs);
    }

    public String toolDenial(Turn work, Step step, ToolRow row, String stop, boolean write,
                      java.util.function.BooleanSupplier materialCurrent) {
        if (stop != null) return stop;
        return checkTool(work, step, row, mapper.turnAccess(work), write, materialCurrent);
    }

    public String checkTool(Turn work, Step step, ToolRow row, TurnAccess live, boolean write,
                             java.util.function.BooleanSupplier materialCurrent) {
        String denial = scopeDenial(work, step, live, row);
        if (denial != null) return denial;
        if (!materialCurrent.getAsBoolean()) return "MATERIAL_UNAVAILABLE";
        if (write && mapper.hasUnseenInput(work.conversationId(), work.turnId(), step.number())) return "NEW_INPUT";
        if (row.definitionVersion() == null || step.definitions().stream().noneMatch(def -> def.name().equals(row.tool()) && def.version() == row.definitionVersion())) return "TOOL_NOT_DECLARED";
        return null;
    }

    public boolean validGrant(WorkAccess.Item work) {
        return works.authorized(work.id(),work.version());
    }

    public java.util.Optional<Boolean> localAudience(Turn work) {
        for (var provider : materials) {
            var verdict = provider.externalCurrent(work);
            if (verdict.isPresent()) return verdict;
        }
        return java.util.Optional.empty();
    }

    public boolean externalInputCurrent(Turn work) {
        var local = localAudience(work);
        if (local.isPresent()) return local.get();
        if (!notices.internal(work.turnId()))
            return channel.turn(work.turnId()).map(channel::mayReply).orElse(false);
        return notices.running(work.turnId()).filter(n -> n.target().equals(work.conversationId())
                && notices.current(n.id(),n.version())
                && (!channel.ownerIngress(n.sourceTurn()) || channel.ownerTurnAllowed(n.sourceTurn()))).isPresent();
    }
}
