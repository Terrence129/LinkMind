package com.linkmind.conversation.turn;

import com.linkmind.conversation.ConversationMapper.SummaryRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.SessionAccess;
import com.linkmind.conversation.turn.Turn.Delta;
import com.linkmind.conversation.turn.Turn.Progress;
import com.linkmind.conversation.turn.Turn.ReasoningEnd;
import com.linkmind.conversation.turn.Turn.ReasoningPart;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.model.ModelClient.Definition;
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
    private final WorkAccess works;
    private final SessionAccess chats;
    private final TurnJournal journal;
    private final InputGuard guard;

    ModelRequests(ConversationMapper mapper, ObjectMapper json, WorkAccess works, SessionAccess chats,
                  TurnJournal journal, InputGuard guard) {
        this.mapper = mapper;
        this.json = json;
        this.works = works;
        this.chats = chats;
        this.journal = journal;
        this.guard = guard;
    }

    @Transactional
    public Optional<Step> startRequest(Turn work, Step step, String purpose, List<UUID> ids, List<UUID> sourceIds,
                                       UUID summary, int tokens, List<Definition> definitions, int decision) {
        return startRequest(work,step,purpose,ids,sourceIds,summary,tokens,definitions,decision,null,null);
    }

    @Transactional
    public Optional<Step> startRequest(Turn work, Step step, String purpose, List<UUID> ids, List<UUID> sourceIds,
                                      UUID summary, int tokens, List<Definition> definitions, int decision, Integer prior, Integer delay) {
        var worker = works.worker(work.conversationId());
        worker.ifPresent(item -> journal.lock(item.mainId()));
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || !chats.available(work.conversationId())
                || worker.filter(item -> !item.state().equals("ACTIVE") || !guard.validGrant(item)).isPresent()) return Optional.empty();
        if (mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) return Optional.empty();
        if (prior!=null && (mapper.hasPendingNativeSteer(work.turnId()) || journal.steerThrough(work.turnId())>step.cutoff()))
            return Optional.empty();
        var covered = new HashSet<>(sourceIds);
        covered.addAll(ids);
        if (!guard.backgroundCurrent(work,step) || !guard.currentOperations(work, step.operations())) return Optional.empty();
        var inputs = step.context().stream().filter(m -> covered.contains(m.id())).toList();
        if (inputs.size() != covered.size()) return Optional.empty();
        String versions = guard.versions(inputs);
        if (!guard.current(work, step.cutoff(), versions, false)) return Optional.empty();
        int number = mapper.nextCallSequence(work.turnId());
        String savedIds = json.writeValueAsString(ids);
        boolean summarizing = purpose.equals("SUMMARY");
        mapper.insertModelCall(work.turnId(), number, purpose, step.cutoff(), savedIds,
                summarizing ? null : step.assistant().id(), json.writeValueAsString(definitions),
                json.writeValueAsString(summarizing ? List.of() : step.operations()));
        mapper.recordAttempt(work.turnId(),number,decision,prior,delay);
        mapper.recordCallInput(work.turnId(), number, savedIds, json.writeValueAsString(sourceIds), summary, tokens);
        if (!summarizing) guard.recordReplyDependencies(step.assistant().id(), covered, step);
        return Optional.of(new Step(number, decision, step.cutoff(), step.context(), step.assistant(),
                new Turn.Inputs(Set.copyOf(ids), Set.copyOf(sourceIds), versions),
                definitions, step.accessVersion(), step.facts(), step.nativeReplies(), step.interruptedTurns(),
                step.operations(), step.audience()));
    }

    @Transactional
    public void account(Turn work, Step call, Result result, BigDecimal cost) {
        journal.lock(work.conversationId());
        mapper.recordCost(work.turnId(), call.number(), cost);
        if (result.fault()!=null)
            mapper.recordFailure(work.turnId(),call.number(),json.writeValueAsString(result.fault()));
        mapper.recordUsage(work.turnId(), call.number(), journal.usage(result));
    }

    @Transactional
    public void closeRequest(Turn work, Step call, Result result) {
        journal.lock(work.conversationId());
        mapper.finishOpenCall(work.turnId(), call.number(), result.reason(), journal.usage(result));
    }

    public List<SummaryRow> summaries(Turn work, Step step) {
        return mapper.listSummaries(work.conversationId(), step.cutoff());
    }

    @Transactional
    public boolean publishSummary(Turn work, Step step, SummaryRow row, List<Message> sources) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) {
            return false;
        }
        if (!guard.current(work, step.cutoff(), guard.versions(sources), true)) return false;
        mapper.insertSummary(row);
        return true;
    }

    @Transactional
    public boolean acceptSummary(Turn work, Step step) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) {
            return false;
        }
        mapper.markCallAccepted(work.turnId(), step.number());
        return true;
    }

    @Transactional
    public boolean accepted(Turn work, Step step) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || journal.steerThrough(work.turnId()) > step.cutoff()) {
            return false;
        }
        acceptInput(work.turnId(), step.number(), step.decision(), json.writeValueAsString(step.inputs().messages()));
        return true;
    }

    @Transactional
    public void retrying(Turn work, int attempt, long delayMs) {
        journal.lock(work.conversationId());
        if (mapper.isRunning(work.turnId())) {
            journal.appendEvent(work.turnId(),"retry",java.util.Map.of("attempt",attempt,"delayMs",delayMs));
        }
    }

    @Transactional
    public boolean acceptedSocket(Turn work, Step step) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || mapper.toolAccess(work.conversationId()).version() != step.accessVersion()) {
            return false;
        }
        acceptInput(work.turnId(), step.number(), step.decision(), json.writeValueAsString(step.inputs().messages()));
        return true;
    }

    private void acceptInput(UUID turn, int number, int decision, String messageIds) {
        mapper.markCallAccepted(turn, number);
        var consumed = mapper.markUserMessagesConsumed(turn, decision, messageIds);
        journal.appendEvent(turn, "accepted", new Progress(decision, consumed));
    }

    @Transactional
    public List<Message> beginNativeSteer(Turn work, Step step, long through) {
        if (!lockSteerScope(work, step) || mapper.needsSteerReceipt(work.turnId(), step.cutoff(), through)) return List.of();
        var messages = mapper.steerMessages(work.conversationId(), work.turnId(), through, step.cutoff());
        if (messages.isEmpty() || messages.getLast().sequence() != through
                || messages.stream().mapToLong(message -> message.text().length()).sum() > 40_000) return List.of();
        // 发送前留下待确认标记。进程若在收到确认前退出，恢复时仍能识别这次不确定的投递。
        mapper.markNativeSteer(work.turnId(), step.number(), through);
        return messages;
    }

    @Transactional
    public boolean nativeSteerInputsCurrent(Turn work, Step step, long through, List<Message> messages) {
        return !messages.isEmpty() && lockSteerScope(work, step)
                && guard.current(work, through, guard.versions(messages), false);
    }

    @Transactional
    public Optional<Step> advanceNativeSteer(Turn work, Step step, long through, List<Message> messages, Result prior) {
        if (!nativeSteerInputsCurrent(work, step, through, messages)) return Optional.empty();
        var ids = messages.stream().map(Message::id).toList();
        mapper.markNativeSteer(work.turnId(), step.number(), null);
        mapper.finishCall(work.turnId(), step.number(), "STEERED", prior == null ? null : journal.usage(prior));
        long sequence = mapper.nextMessageSequence(work.conversationId());
        Message reply = mapper.insertMessage(UUID.randomUUID(), work.conversationId(), work.turnId(),
                sequence, "assistant", null, "");
        int number = mapper.nextCallSequence(work.turnId());
        int decision = step.decision() + 1;
        String messageIds = json.writeValueAsString(ids);
        var sourceIds = new LinkedHashSet<>(step.inputs().sources());
        sourceIds.addAll(step.inputs().messages());
        sourceIds.addAll(ids);
        mapper.insertModelCall(work.turnId(), number, "FOLLOW_UP", through, messageIds, reply.id(),
                json.writeValueAsString(step.definitions()), json.writeValueAsString(step.operations()));
        mapper.recordAttempt(work.turnId(),number,decision,null,null);
        // The provider owns the continuation context, so a local size estimate is unavailable.
        mapper.recordCallInput(work.turnId(), number, messageIds, json.writeValueAsString(sourceIds), null, null);
        var priorInputs = new HashSet<>(sourceIds);
        priorInputs.add(step.assistant().id());
        guard.recordReplyDependencies(reply.id(), priorInputs, step);
        acceptInput(work.turnId(), number, decision, messageIds);
        var context = new java.util.ArrayList<>(step.context());
        context.addAll(messages);
        String versions = guard.versions(context.stream().filter(m -> sourceIds.contains(m.id())).toList());
        return Optional.of(new Step(number, decision, through, List.copyOf(context), reply,
                new Turn.Inputs(Set.copyOf(ids), sourceIds, versions), step.definitions(),
                step.accessVersion(), step.facts(), step.nativeReplies(), step.interruptedTurns(), step.operations(), step.audience()));
    }

    @Transactional
    public void rejectNativeSteer(Turn work, Step step) {
        journal.lock(work.conversationId());
        mapper.markNativeSteer(work.turnId(), step.number(), null);
    }

    private boolean lockSteerScope(Turn work, Step step) {
        guard.lockToolScope(work);
        return mapper.isRunning(work.turnId()) && chats.available(work.conversationId()) && guard.callInputsCurrent(work, step)
                && mapper.toolAccess(work.conversationId()).version() == step.accessVersion()
                && works.worker(work.conversationId()).map(guard::validGrant).orElse(true);
    }

    @Transactional
    public boolean delta(Turn work, Step step, String text) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || journal.steerThrough(work.turnId()) > step.cutoff()) {
            return false;
        }
        Message assistant = step.assistant();
        mapper.appendMessageText(assistant.id(), text);
        journal.appendEvent(work.turnId(), "delta", new Delta(assistant.id(), assistant.sequence(), text));
        return true;
    }

    @Transactional
    public boolean reasoning(Turn work, Step step, String block, String text) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId()) || journal.steerThrough(work.turnId()) > step.cutoff()) return false;
        mapper.appendReasoning(work.turnId(), step.number(), block, text);
        journal.appendEvent(work.turnId(), "reasoning", new ReasoningPart(work.turnId(), step.number(), block, text, null));
        return true;
    }

    @Transactional
    public void settleReasoning(Turn work, Step step, String outcome) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) return;
        String settled = !"MODEL_STEER_UNCERTAIN".equals(outcome) && journal.steerThrough(work.turnId()) > step.cutoff()
                ? "STEERED" : outcome;
        if (mapper.settleReasoning(work.turnId(), step.number(), settled) > 0) {
            journal.appendEvent(work.turnId(), "reasoningEnd", new ReasoningEnd(step.number(), settled));
        }
    }
}
