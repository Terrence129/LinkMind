package com.linkmind.agent;

import com.linkmind.agent.context.ContextWindow.Plan;
import com.linkmind.agent.context.ContextWindow.SummaryResult;
import com.linkmind.agent.context.ContextWindow;
import com.linkmind.agent.context.RequestContext;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.context.StepContext;
import com.linkmind.conversation.session.ConversationHistory;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.ModelRequests;
import com.linkmind.conversation.turn.Turn.NativeUse;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.model.ModelClient.Input;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelClient;
import com.linkmind.model.ModelFailure;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Component
final class ModelStep {
    private final ScheduledExecutorService streamTimers = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    private final ContextWindow context;
    private final int mergeMillis;
    private final int mergeBytes;
    private final TurnJournal journal;
    private final InputGuard guard;
    private final ConversationHistory history;
    private final StepContext contexts;
    private final ModelRequests requestsLog;
    private final ModelClient model;
    private final RequestContext requests;
    private final ObjectMapper json;

    ModelStep(TurnJournal journal, InputGuard guard, ConversationHistory history, StepContext contexts, ModelRequests requestsLog, ModelClient model,
              RequestContext requests, ContextWindow context, ObjectMapper json,
              @Value("${linkmind.events.merge-millis}") int mergeMillis,
              @Value("${linkmind.events.merge-bytes}") int mergeBytes) {
        if (mergeMillis < 0 || mergeMillis > 1000 || mergeBytes < 1 || mergeBytes > 65_536) {
            throw new IllegalArgumentException("Invalid LINKMIND_EVENT_MERGE_MILLIS or LINKMIND_EVENT_MERGE_BYTES");
        }
        this.context = context;
        this.mergeMillis = mergeMillis;
        this.mergeBytes = mergeBytes;
        this.journal = journal;
        this.guard = guard;
        this.history = history;
        this.contexts = contexts;
        this.requestsLog = requestsLog;
        this.model = model;
        this.requests = requests;
        this.json = json;
    }

    Attempt decide(Turn turn, Map<UUID, Input> exchanges, Map<UUID, NativeUse> uses,
                   String purpose, int decision, ExecutionBudget budget) {
        for (int refresh = 0; ; refresh++) {
            budget.require();
            var prepared = contexts.prepare(turn, uses);
            if (prepared.isEmpty()) return null;
            try {
                return decision(turn, prepared.get(), exchanges, purpose, decision, budget);
            } catch (ModelFailure failure) {
                if (refresh > 0 || !"CONTEXT_CHANGED".equals(failure.getMessage())) throw failure;
            }
        }
    }

    private Attempt decision(Turn turn, Step step, Map<UUID, Input> exchanges, String purpose, int decision, ExecutionBudget budget) {
        var materials = requests.assemble(turn, step, exchanges, purpose);
        var base = materials.base();
        var entries = materials.entries();
        budget.feedback.contribute(step, turn.settings().maxSteps() - decision, base);
        var planningStep = decision == turn.settings().maxSteps()
                ? step.forDecision(decision, step.definitions().stream().filter(d -> step.declared(d.name()).orElseThrow().policy().completion() != AgentTool.Completion.CONTINUE).toList()) : step;
        var policy = turn.settings().context();
        int retries = policy == null ? 0 : policy.overflowRetries();
        for (int retry = 0; retry <= retries; retry++) {
            budget.require();
            boolean overflow = retry > 0;
            Plan plan = context.plan(turn, planningStep, base, entries, overflow,
                    (inputs, ids, output) -> summarize(turn, step, inputs, ids, output, budget));
            budget.require();
            Attempt attempt = perform(turn,step,plan,overflow ? "RETRY" : purpose,decision,budget,null);
            var call = attempt.call();
            var result = attempt.result();
            boolean emitted = attempt.emitted();
            if ("OUTPUT_TRUNCATED".equals(result.reason()) && !emitted && call.decision() < turn.settings().maxSteps()
                    && call.facts().stream().anyMatch(fact -> turn.turnId().equals(fact.turnId())
                        && "SUCCEEDED".equals(fact.state()) && step.declared(fact.tool()).map(t -> !t.policy().read()).orElse(false))) {
                requestsLog.closeRequest(turn, call, result);
                return reportCommittedWork(turn,call,plan,budget);
            }
            if ("OUTPUT_TRUNCATED".equals(result.reason()) && !emitted && call.decision() == decision
                    && decision < turn.settings().maxSteps() && !budget.retriedContinuation
                    && "TOOL_CONTINUATION".equals(purpose) && !call.operations().isEmpty()) {
                budget.retriedContinuation = true;
                requestsLog.closeRequest(turn,call,result);
                return decision(turn,step,exchanges,"RETRY",decision+1,budget);
            }
            if (result.reason().equals("CONTEXT_FULL") && call.decision() == decision && !emitted && retry < retries && policy.autoCompact()) {
                requestsLog.closeRequest(turn, call, result);
            } else {
                return attempt;
            }
        }
        throw new ModelFailure("CONTEXT_FULL");
    }

    /** A response can exhaust its output allowance after a write is already durable. Give the
     * owner a read-only report without repeating any action or replaying discarded material. */
    private Attempt reportCommittedWork(Turn turn, Step step, Plan plan, ExecutionBudget budget) {
        budget.require();
        var inputs = new ArrayList<Input>();
        inputs.add(new Input("system", "The last response reached its output limit before producing a reply. "
                + "Reply in the user's language with a brief account of actual progress and any unfinished parts. "
                + "Use the user's description of the target. Include only confirmed outcomes; omit internal identifiers and speculation."));
        var ids = new ArrayList<UUID>();
        var visible = new HashSet<>(plan.visibleIds());
        var content = history.content(step.context());
        for (Message message : step.context()) {
            if (visible.contains(message.id()) && turn.turnId().equals(message.turnId()) && "user".equals(message.role())) {
                inputs.add(new Input("user",content.apply(message)));
                ids.add(message.id());
            }
        }
        var receipts = step.facts().stream().filter(fact -> turn.turnId().equals(fact.turnId())).toList();
        inputs.add(new Input("system", "Operation receipts in this turn, including any partial or pending outcomes: " + json.writeValueAsString(receipts)));
        int tokens = model.estimate(turn.choice(),turn.settings().forSummary(),inputs,List.of(),plan.output());
        var report = new Plan(inputs,ids,List.of(),List.of(),null,plan.output(),tokens);
        return perform(turn,step,report,"RETRY",step.decision()+1,budget,null);
    }

    private SummaryResult summarize(Turn turn, Step step, List<Input> inputs, List<UUID> ids, int output,
                                    ExecutionBudget budget) {
        budget.require();
        int tokens = model.estimate(turn.choice(), turn.settings(), inputs, List.of(), output);
        var text = new StringBuilder();
        var plan = new Plan(inputs,List.of(),ids,List.of(),null,output,tokens);
        var attempt = perform(turn,step,plan,"SUMMARY",0,budget,text);
        requestsLog.closeRequest(turn,attempt.call(),attempt.result());
        return new SummaryResult(attempt.call().number(), attempt.result().reason().equals("STOP") ? text.toString() : "");
    }

    /** Retry the same decision with the original verified plan. Never re-enter the tool dispatcher
     * to reconstruct the exchange. Each actual request gets its own accounting and provenance. */
    private Attempt perform(Turn turn, Step step, Plan plan, String purpose, int decision,
                            ExecutionBudget budget, StringBuilder summary) {
        boolean summarizing = summary != null;
        Integer previous = null, delay = null;
        for (int repeated=0; ; repeated++) {
            budget.require();
            boolean reportOnly = previous!=null && budget.effects;
            var definitions = reportOnly ? List.<ModelClient.Definition>of() : plan.definitions();
            String stage = summarizing || previous==null ? purpose : "RETRY";
            var admitted = requestsLog.startRequest(turn,step,stage,plan.visibleIds(),plan.sourceIds(),
                    plan.summaryId(),plan.tokens(),definitions,decision,previous,delay);
            if (admitted.isEmpty()) throw new ModelFailure(previous == null ? "CONTEXT_CHANGED" : "MATERIAL_UNAVAILABLE");
            Step call = admitted.get();
            // Provider previews can echo inputs. Keep private material and tool receipts out of previews.
            boolean preview = !call.hasPrivateContext() && plan.summaryId()==null && call.facts().isEmpty()
                    && turn.resumedFrom()==null && plan.inputs().stream().allMatch(i -> i.nativeItems().isEmpty());
            var output = new CallOutput(turn,call,preview,budget);
            Result result;
            boolean emitted;
            try {
                if (summarizing) {
                    summary.setLength(0);
                    result = generate(turn,call,plan.inputs(),definitions,plan.output(),budget,
                            () -> requestsLog.acceptSummary(turn,admitted.get()), chunk -> {
                                summary.append(chunk);
                                return summary.length()<=100_000;
                            },null,null);
                } else {
                    result = generate(turn,call,plan.inputs(),definitions,plan.output(),budget,
                            () -> requestsLog.accepted(turn,admitted.get()),output::reply,output::thought,output);
                }
            } finally {
                emitted = output.flush();
            }
            call = output.call;
            output.reasoning.settle(result.reason());
            requestsLog.account(turn,call,result,budget.account(result));
            if ("CONTEXT_CHANGED".equals(result.reason())) {
                requestsLog.closeRequest(turn,call,result);
                throw new ModelFailure(previous==null ? "CONTEXT_CHANGED" : "MATERIAL_UNAVAILABLE");
            }
            long wait = emitted || call.decision()!=decision || budget.uncertain || budget.stopped()!=null
                    ? 0 : budget.recovery.reserve(result,repeated,budget.remaining());
            if (wait==0) return new Attempt(call,result,emitted);
            requestsLog.retrying(turn,repeated+1,wait);
            String stop = model.waitForRetry(turn.turnId(),call.cutoff(),wait);
            if (stop!=null) return new Attempt(call,Result.failure(stop,result.usage()),false);
            requestsLog.closeRequest(turn,call,result);
            previous = call.number();
            delay = Math.toIntExact(wait);
        }
    }

    private Result generate(Turn turn, Step call, List<Input> inputs, List<ModelClient.Definition> definitions, int output,
                            ExecutionBudget budget, java.util.function.BooleanSupplier accepted,
                            java.util.function.Predicate<String> delta, ModelClient.Reasoning reasoning,
                            ModelClient.Steering steering) {
        try {
            var settings = reasoning == null ? turn.settings().forSummary() : turn.settings();
            model.steer(turn.turnId(), journal.steerThrough(turn.turnId()));
            return model.generate(turn.turnId(), call.cutoff(), turn.choice(), settings, inputs, definitions, output,
                    budget.remaining(), accepted, delta, reasoning,
                    settings.costUsd().signum() == 0 ? steering : null, () -> guard.callInputsCurrent(turn, call));
        } catch (ModelFailure failure) {
            return Result.failure(failure.getMessage(), null);
        }
    }

    private final class CallOutput implements ModelClient.Steering {
        private final Turn turn;
        private final boolean showReasoning;
        private final ExecutionBudget budget;
        private Step call;
        private StreamBuffer text;
        private ReasoningPreview reasoning;

        CallOutput(Turn turn, Step call, boolean showReasoning, ExecutionBudget budget) {
            this.turn = turn;
            this.showReasoning = showReasoning;
            this.budget = budget;
            reset(call);
        }

        private void reset(Step next) {
            call = next;
            text = new StreamBuffer(streamTimers, mergeMillis, mergeBytes,
                    chunk -> requestsLog.delta(turn, next, chunk), () -> model.cancel(turn.turnId()));
            reasoning = new ReasoningPreview(turn, next, showReasoning);
        }

        boolean reply(String chunk) {
            reasoning.beforeReply();
            return text.accept(chunk);
        }

        void thought(String block, String chunk) {
            reasoning.accept(block, chunk);
        }

        boolean flush() {
            reasoning.flush();
            return text.finish();
        }

        @Override
        public boolean initialAccepted() {
            return requestsLog.acceptedSocket(turn, call);
        }

        private List<Message> pending = List.of();

        @Override
        public ModelClient.SteerBatch inputs(long through) {
            if (call.decision() >= turn.settings().maxSteps() || budget.stopped() != null) return null;
            var messages = requestsLog.beginNativeSteer(turn, call, through);
            if (messages.isEmpty()) return null;
            pending = messages;
            return requests.steeringInputs(turn, call, through, pending);
        }

        @Override
        public boolean canContinue(ModelClient.SteerBatch batch) {
            return pending.stream().map(Message::id).toList().equals(batch.ids())
                    && requestsLog.nativeSteerInputsCurrent(turn, call, batch.through(), pending);
        }

        @Override
        public boolean advance(ModelClient.SteerBatch batch, Result prior) {
            flush();
            reasoning.settle("STEERED");
            if (!pending.stream().map(Message::id).toList().equals(batch.ids())) return false;
            var next = requestsLog.advanceNativeSteer(turn, call, batch.through(), pending, prior);
            if (next.isEmpty()) return false;
            if (prior != null) requestsLog.account(turn, call, prior, budget.account(prior));
            reset(next.get());
            return true;
        }

        @Override
        public void rejected() {
            requestsLog.rejectNativeSteer(turn, call);
        }
    }

    private final class ReasoningPreview {
        private final Turn turn;
        private final Step call;
        private final boolean showText;
        private final Map<String, StreamBuffer> blocks = new LinkedHashMap<>();
        private final Set<String> seen = new java.util.HashSet<>();
        private int remaining = 12_000;
        private int segment;
        private boolean thinking;

        ReasoningPreview(Turn turn, Step call, boolean showText) {
            this.turn = turn;
            this.call = call;
            this.showText = showText;
        }

        void accept(String block, String text) {
            String key = segment + ":" + block;
            if (!seen.contains(key)) {
                if (seen.size() >= 16) return;
                seen.add(key);
                if (!requestsLog.reasoning(turn, call, key, "")) return;
                thinking = true;
            }
            if (!showText || text.isEmpty() || remaining <= 0) return;
            int end = Math.min(remaining, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            remaining -= end;
            var buffer = blocks.computeIfAbsent(key, name -> new StreamBuffer(streamTimers, mergeMillis, mergeBytes,
                    chunk -> requestsLog.reasoning(turn, call, name, chunk), () -> model.cancel(turn.turnId())));
            buffer.accept(text.substring(0, end));
        }

        void beforeReply() {
            if (!thinking) return;
            thinking = false;
            flush();
            settle("COMPLETED");
            segment++;
        }

        void flush() {
            blocks.values().forEach(StreamBuffer::finish);
            blocks.clear();
        }

        void settle(String outcome) {
            if (!seen.isEmpty()) requestsLog.settleReasoning(turn, call, outcome);
        }
    }

    record Attempt(Step call, Result result, boolean emitted) {}

    @PreDestroy
    void stop() {
        streamTimers.shutdownNow();
    }
}
