package com.linkmind.conversation.turn;

import com.linkmind.conversation.ConversationMapper.SummaryRow;
import com.linkmind.conversation.ConversationMapper.ModelCall;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.Turn.Progress;
import com.linkmind.conversation.turn.Turn.ReasoningEnd;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.agent.context.ContextWindow.Plan;
import com.linkmind.model.ModelClient.Result;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class ModelRequests {
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final TurnJournal journal;
    private final InputGuard guard;

    ModelRequests(ConversationMapper mapper, ObjectMapper json, TurnJournal journal, InputGuard guard) {
        this.mapper = mapper;
        this.json = json;
        this.journal = journal;
        this.guard = guard;
    }

    @Transactional
    public Optional<Step> startRequest(Turn work, Step step, String purpose, Plan plan, int decision, Integer prior, Integer delay) {
        var ids = plan.visibleIds();
        var sourceIds = plan.sourceIds();
        var definitions = plan.prompt().tools();
        var covered = new HashSet<>(sourceIds);
        covered.addAll(ids);
        var inputs = step.context().stream().filter(m -> covered.contains(m.id())).toList();
        if (inputs.size() != covered.size()) return Optional.empty();
        var selected = new Turn.Inputs(Set.copyOf(ids), Set.copyOf(sourceIds), guard.versions(inputs));
        if (!guard.admit(work, step, selected, prior != null)) return Optional.empty();
        boolean summarizing = purpose.equals("SUMMARY");
        int number = mapper.insertModelCall(new ModelCall(work.turnId(), purpose, step.cutoff(), json.writeValueAsString(ids),
                summarizing ? null : step.assistant().id(), json.writeValueAsString(definitions),
                json.writeValueAsString(summarizing ? List.of() : step.operations()), json.writeValueAsString(sourceIds),
                plan.summaryId(), plan.tokens(), decision, prior, delay));
        if (!summarizing) guard.recordReplyDependencies(step.assistant().id(), covered, step);
        return Optional.of(step.request(number, decision, selected, definitions));
    }

    @Transactional
    public void account(Turn work, Step call, Result result, BigDecimal cost) {
        journal.lock(work.conversationId());
        recordUsage(work, call, result, cost);
    }

    private void recordUsage(Turn work, Step call, Result result, BigDecimal cost) {
        var usage = result.usage();
        if (usage != null && call.audience().protection() != null) {
            var counts = json.createObjectNode();
            for (var field : List.of("input_tokens", "output_tokens", "prompt_tokens", "completion_tokens",
                    "total_tokens", "prompt_cache_hit_tokens", "prompt_cache_miss_tokens")) {
                if (usage.path(field).isIntegralNumber() && usage.path(field).canConvertToLong())
                    counts.put(field, usage.path(field).asLong());
            }
            usage = counts;
        }
        mapper.recordAccounting(work.turnId(), call.number(), cost, usage == null ? null : json.writeValueAsString(usage),
                result.fault() == null ? null : json.writeValueAsString(result.fault()));
    }

    @Transactional
    public void closeRequest(Turn work, Step call, Result result) {
        journal.lock(work.conversationId());
        mapper.finishCall(work.turnId(), call.number(), result.reason(), true);
    }

    public List<SummaryRow> summaries(Turn work, Step step) {
        return mapper.listSummaries(work.conversationId(), step.cutoff());
    }

    private boolean lockAccess(Turn work, Step step) {
        journal.lock(work.conversationId());
        var live = mapper.turnAccess(work);
        return live != null && live.cursor() != null && live.available() && live.version() == step.accessVersion();
    }

    @Transactional
    public boolean publishSummary(Turn work, Step step, SummaryRow row, List<Message> sources) {
        if (!lockAccess(work, step)) return false;
        if (!guard.current(work, step.cutoff(), guard.versions(sources), true)) return false;
        mapper.insertSummary(row);
        return true;
    }

    @Transactional
    public boolean accepted(Turn work, Step step, boolean socket) {
        if (socket || step.decision() == 0) {
            if (!lockAccess(work, step)) return false;
        } else {
            journal.lock(work.conversationId());
            if (mapper.runningSteerThrough(work.turnId()).filter(cursor -> cursor <= step.cutoff()).isEmpty()) return false;
        }
        acceptInput(work.turnId(), step.number(), step.decision());
        return true;
    }

    @Transactional
    public void retrying(Turn work, int attempt, long delayMs) {
        journal.lock(work.conversationId());
        if (mapper.isRunning(work.turnId())) {
            journal.appendEvent(work.turnId(),"retry",java.util.Map.of("attempt",attempt,"delayMs",delayMs));
        }
    }

    private void acceptInput(UUID turn, int number, int decision) {
        var consumed = mapper.acceptInput(turn, number, decision);
        if (decision > 0) journal.appendEvent(turn, "accepted", new Progress(decision, consumed));
    }

    @Transactional
    public List<Message> beginNativeSteer(Turn work, Step step, long through) {
        if (!guard.admit(work, step, step.inputs(), false) || mapper.needsSteerReceipt(work.turnId(), step.cutoff(), through)) return List.of();
        var messages = mapper.steerMessages(work.conversationId(), work.turnId(), through, step.cutoff());
        if (messages.isEmpty() || messages.getLast().sequence() != through
                || messages.stream().mapToLong(message -> message.text().length()).sum() > 40_000) return List.of();
        // 发送前留下待确认标记。进程若在收到确认前退出，恢复时仍能识别这次不确定的投递。
        mapper.markNativeSteer(work.turnId(), step.number(), through);
        return messages;
    }

    @Transactional
    public boolean nativeSteerInputsCurrent(Turn work, Step step, long through, List<Message> messages) {
        return !messages.isEmpty() && guard.admit(work, step, step.inputs(), false)
                && guard.current(work, through, guard.versions(messages), false);
    }

    @Transactional
    public Optional<Step> advanceNativeSteer(Turn work, Step step, long through, List<Message> messages, Result prior, BigDecimal cost) {
        if (!nativeSteerInputsCurrent(work, step, through, messages)) return Optional.empty();
        var ids = messages.stream().map(Message::id).toList();
        mapper.markNativeSteer(work.turnId(), step.number(), null);
        if (prior != null) recordUsage(work, step, prior, cost);
        mapper.finishCall(work.turnId(), step.number(), "STEERED");
        Message reply = mapper.newReply(work);
        int decision = step.decision() + 1;
        String messageIds = json.writeValueAsString(ids);
        var sourceIds = new LinkedHashSet<>(step.inputs().sources());
        sourceIds.addAll(step.inputs().messages());
        sourceIds.addAll(ids);
        // The provider owns the continuation context, so a local size estimate is unavailable.
        int number = mapper.insertModelCall(new ModelCall(work.turnId(), "FOLLOW_UP", through, messageIds, reply.id(),
                json.writeValueAsString(step.definitions()), json.writeValueAsString(step.operations()),
                json.writeValueAsString(sourceIds), null, null, decision, null, null));
        var priorInputs = new HashSet<>(sourceIds);
        priorInputs.add(step.assistant().id());
        guard.recordReplyDependencies(reply.id(), priorInputs, step);
        acceptInput(work.turnId(), number, decision);
        var context = new java.util.ArrayList<>(step.context());
        context.addAll(messages);
        String versions = guard.versions(context.stream().filter(m -> sourceIds.contains(m.id())).toList());
        return Optional.of(new Step(number, decision, through, List.copyOf(context), reply,
                new Turn.Inputs(Set.copyOf(ids), sourceIds, versions), step.definitions(),
                step.facts(), step.nativeReplies(), step.interruptedTurns(), step.operations(), step.audience()));
    }

    @Transactional
    public void rejectNativeSteer(Turn work, Step step) {
        journal.lock(work.conversationId());
        mapper.markNativeSteer(work.turnId(), step.number(), null);
    }

    @Transactional
    public boolean localSummary(Turn work, Step step, String text) {
        if (step.audience().protection() == null || text == null || text.isBlank()) return false;
        journal.lock(work.conversationId());
        return guard.modelInputsCurrent(work, step) && (!mapper.replyEmpty(step.assistant().id())
                || mapper.appendMessageText(work.turnId(), step.cutoff(), step.assistant().id(), text));
    }

    @Transactional
    public boolean delta(Turn work, Step step, String text) {
        if (step.audience().protection() != null) return false;
        journal.lock(work.conversationId());
        return mapper.appendMessageText(work.turnId(), step.cutoff(), step.assistant().id(), text);
    }

    @Transactional
    public boolean reasoning(Turn work, Step step, String block, String text) {
        if (step.audience().protection() != null) return false;
        journal.lock(work.conversationId());
        return mapper.appendReasoning(work.turnId(), step.cutoff(), step.number(), block, text);
    }

    @Transactional
    public void settleReasoning(Turn work, Step step, String outcome) {
        journal.lock(work.conversationId());
        var cursor = mapper.runningSteerThrough(work.turnId());
        if (cursor.isEmpty()) return;
        String settled = !"MODEL_STEER_UNCERTAIN".equals(outcome) && cursor.get() > step.cutoff()
                ? "STEERED" : outcome;
        if (mapper.settleReasoning(work.turnId(), step.number(), settled) > 0) {
            journal.appendEvent(work.turnId(), "reasoningEnd", new ReasoningEnd(step.number(), settled));
        }
    }
}
