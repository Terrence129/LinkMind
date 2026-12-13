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
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelFault;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class TurnCompletion {
    private final DreamingJobs dreaming;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final WorkAccess works;
    private final ConversationMemoryMapper dependencies;
    private final ChannelMapper channel;
    private final TurnJournal journal;
    private final ChannelTurns channels;

    TurnCompletion(DreamingJobs dreaming, ConversationMapper mapper, ObjectMapper json, WorkAccess works,
                   ConversationMemoryMapper dependencies, ChannelMapper channel, TurnJournal journal,
                   ChannelTurns channels) {
        this.dreaming = dreaming;
        this.mapper = mapper;
        this.json = json;
        this.works = works;
        this.dependencies = dependencies;
        this.channel = channel;
        this.journal = journal;
        this.channels = channels;
    }

    @Transactional
    public StepFinish finish(Turn work, Step step, String reason, JsonNode usage) {
        boolean ownerChannel = channel.ownerIngress(work.turnId());
        boolean external = "EXTERNAL".equals(works.entry(work.conversationId()));
        var connection = external || ownerChannel ? channel.lockTurn(work.owner(),work.turnId()) : Optional.<ChannelMapper.Connection>empty();
        journal.lock(work.conversationId());
        var cursor = mapper.runningSteerThrough(work.turnId());
        if (cursor.isEmpty()) {
            return StepFinish.STOP;
        }
        if (mapper.hasPendingNativeSteer(work.turnId())) reason = "MODEL_STEER_UNCERTAIN";
        else if (cursor.get() > step.cutoff()) reason = "STEERED";
        mapper.finishCall(work.turnId(), step.number(), reason, usage == null ? null : json.writeValueAsString(usage));
        if ("STEERED".equals(reason)) return StepFinish.STEERED;
        if (!"STOP".equals(reason)) {
            journal.endTurn(work.turnId(), ModelFault.recoverable(reason) ? "INTERRUPTED" : "FAILED", reason);
            return StepFinish.STOP;
        }
        boolean followUp = mapper.hasFollowUp(work.turnId(), step.cutoff());
        if (!followUp) {
            if ((external || ownerChannel) && !channels.queueChannelReply(work, step, connection.orElse(null))) return StepFinish.STOP;
            if (works.worker(work.conversationId()).filter(item -> "ACTIVE".equals(item.state())).isPresent()
                    && works.liveTurns(work.conversationId()).stream().noneMatch(id -> !id.equals(work.turnId()))) {
                journal.endTurn(work.turnId(), "INTERRUPTED", "WORK_REPORT_MISSING");
                return StepFinish.STOP;
            }
            if (!external && !ownerChannel && work.resumedFrom()==null && !step.background().facts().isEmpty()
                    && step.operations().isEmpty() && step.number()==1) {
                for (var reply:mapper.listReplies(work.turnId())) {
                    if (step.assistant().id().equals(reply.id()) &&
                            IndependentReply.verified(work.turnId(),step.context(),reply.text()))
                        dependencies.markIndependent(work.turnId(),reply.id(),reply.text());
                }
            }
            journal.endTurn(work.turnId(), "COMPLETED", reason);
            if (!external) dreaming.enqueue(work.turnId());
        }
        return followUp ? StepFinish.FOLLOW_UP : StepFinish.STOP;
    }

    @Transactional
    public ProposalAdmission saveProposals(Turn work, Step step, Result result, List<Proposal> proposals) {
        journal.lock(work.conversationId());
        var cursor = mapper.runningSteerThrough(work.turnId());
        if (cursor.isEmpty()) {
            return ProposalAdmission.STOP;
        }
        if (cursor.get() > step.cutoff()) {
            mapper.finishCall(work.turnId(), step.number(), "STEERED", journal.usage(result));
            return ProposalAdmission.STEERED;
        }
        var previous = proposals.isEmpty() ? Map.<String, Proposal>of() : mapper.existingProposals(work.turnId(), proposals);
        var ids = new HashSet<String>();
        var pending = new java.util.ArrayList<ToolRow>();
        for (int index = 0; index < proposals.size(); index++) {
            var proposal = proposals.get(index);
            var existing = previous.get(proposal.id());
            if (!ids.add(proposal.id()) || existing != null && !existing.equals(proposal)) {
                mapper.finishCall(work.turnId(), step.number(), "TOOL_CALL_CONFLICT", journal.usage(result));
                journal.endTurn(work.turnId(), "FAILED", "TOOL_CALL_CONFLICT");
                return ProposalAdmission.STOP;
            }
            if (existing != null) continue;
            Integer version = step.definitions().stream().filter(d -> d.name().equals(proposal.name()))
                    .map(Definition::version).findFirst().orElse(null);
            pending.add(new ToolRow(work.conversationId(), UUID.randomUUID(), work.turnId(), step.number(), index, proposal.id(),
                    proposal.name(), version, step.accessVersion(), proposal.fingerprint(), "PROPOSED", null, null));
        }
        mapper.finishCall(work.turnId(), step.number(), result.reason(), journal.usage(result));
        if (!pending.isEmpty()) mapper.insertTools(pending);
        return ProposalAdmission.ADMITTED;
    }
}
