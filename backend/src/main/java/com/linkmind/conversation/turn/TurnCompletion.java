package com.linkmind.conversation.turn;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.memory.ConversationMemoryMapper;
import com.linkmind.conversation.turn.Turn.Proposal;
import com.linkmind.conversation.turn.Turn.ProposalAdmission;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.StepFinish;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelFault;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public record TurnCompletion(DreamingJobs dreaming, ConversationMapper mapper, WorkAccess works,
                             ConversationMemoryMapper dependencies, ChannelMapper channel, TurnJournal journal,
                             ChannelTurns channels, TransactionTemplate tx, ResultBindings results) {
    public StepFinish finish(Turn work, Step step, String reason) {
        return tx.execute(status -> finishLocked(work, step, reason));
    }

    private StepFinish finishLocked(Turn work, Step step, String reason) {
        // Use the captured route only for lock order. Verify it under the conversation lock.
        var scope = step.audience().scope();
        boolean ownerChannel = scope.ownerIngress();
        boolean external = "EXTERNAL".equals(scope.entry());
        if (scope.webOwner()) results.lockPending(work);
        var connection = external || ownerChannel ? channel.lockTurn(work.owner(),work.turnId()) : Optional.<ChannelMapper.Connection>empty();
        journal.lock(work.conversationId());
        var live = mapper.turnAccess(work);
        if (live == null || live.cursor() == null) return StepFinish.STOP;
        if (mapper.hasPendingNativeSteer(work.turnId())) reason = "MODEL_STEER_UNCERTAIN";
        else if (live.cursor() > step.cutoff()) reason = "STEERED";
        else if (!scope.entry().equals(live.entry()) || ownerChannel != live.ownerIngress()) reason = "EXTERNAL_ACCESS_CHANGED";
        mapper.finishCall(work.turnId(), step.number(), reason);
        if (!"STOP".equals(reason)) results.discard(work.turnId());
        if ("STEERED".equals(reason)) return StepFinish.STEERED;
        if (!"STOP".equals(reason)) {
            journal.endTurn(work.turnId(), ModelFault.recoverable(reason) ? "INTERRUPTED" : "FAILED", reason);
            return StepFinish.STOP;
        }
        if (mapper.hasFollowUp(work.turnId(), step.cutoff())) {
            results.discard(work.turnId());
            return StepFinish.FOLLOW_UP;
        }
        if ((external || ownerChannel) && !channels.queueChannelReply(work, step, connection.orElse(null)))
            return StepFinish.STOP;
        if ("WORKER".equals(scope.entry())
                && works.worker(work.conversationId()).filter(item -> "ACTIVE".equals(item.state())).isPresent()
                && works.liveTurns(work.conversationId()).stream().allMatch(work.turnId()::equals)) {
            journal.endTurn(work.turnId(), "INTERRUPTED", "WORK_REPORT_MISSING");
            return StepFinish.STOP;
        }
        if (!external && !ownerChannel && work.resumedFrom() == null && step.hasPrivateContext()
                && step.operations().isEmpty() && step.number() == 1) {
            for (var reply : mapper.listReplies(work.turnId())) {
                if (step.assistant().id().equals(reply.id()) && IndependentReply.verified(work.turnId(), step.context(), reply.text()))
                    dependencies.markIndependent(work.turnId(), reply.id(), reply.text());
            }
        }
        results.finish(work, step, scope.webOwner() && live.allowed() && live.available()
                && !live.queued() && live.version() == step.accessVersion());
        journal.endTurn(work.turnId(), "COMPLETED", reason);
        if (!external) dreaming.enqueue(work.turnId());
        return StepFinish.STOP;
    }

    public ProposalAdmission saveProposals(Turn work, Step step, List<Proposal> proposals) {
        return tx.execute(status -> saveLocked(work, step, proposals));
    }

    private ProposalAdmission saveLocked(Turn work, Step step, List<Proposal> proposals) {
        journal.lock(work.conversationId());
        var cursor = mapper.runningSteerThrough(work.turnId());
        if (cursor.isEmpty()) {
            return ProposalAdmission.STOP;
        }
        if (cursor.get() > step.cutoff()) {
            mapper.finishCall(work.turnId(), step.number(), "STEERED");
            return ProposalAdmission.STEERED;
        }
        var previous = proposals.isEmpty() ? Map.<String, Proposal>of() : mapper.existingProposals(work.turnId(), proposals);
        var ids = new HashSet<String>();
        var pending = new java.util.ArrayList<ToolRow>();
        for (int index = 0; index < proposals.size(); index++) {
            var proposal = proposals.get(index);
            var existing = previous.get(proposal.id());
            if (!ids.add(proposal.id()) || existing != null && !existing.equals(proposal)) {
                mapper.finishCall(work.turnId(), step.number(), "TOOL_CALL_CONFLICT");
                journal.endTurn(work.turnId(), "FAILED", "TOOL_CALL_CONFLICT");
                return ProposalAdmission.STOP;
            }
            if (existing != null) continue;
            Integer version = step.definitions().stream().filter(d -> d.name().equals(proposal.name()))
                    .map(Definition::version).findFirst().orElse(null);
            pending.add(new ToolRow(work.conversationId(), UUID.randomUUID(), work.turnId(), step.number(), index, proposal.id(),
                    proposal.name(), version, step.accessVersion(), proposal.fingerprint(), "PROPOSED", null, null));
        }
        mapper.finishCall(work.turnId(), step.number(), "TOOL_CALLS");
        if (!pending.isEmpty()) mapper.insertTools(pending);
        return ProposalAdmission.ADMITTED;
    }
}
