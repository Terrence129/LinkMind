package com.linkmind.agent;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.ConversationStore;
import com.linkmind.conversation.ConversationStore.NativeUse;
import com.linkmind.conversation.ConversationStore.Message;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.agent.ContextWindow.Plan;
import com.linkmind.agent.ContextWindow.SummaryResult;
import org.springframework.beans.factory.annotation.Value;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelClient;
import com.linkmind.model.ModelClient.Input;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelFailure;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Component
public class ConversationExecutor {
    private static final Logger log = LoggerFactory.getLogger(ConversationExecutor.class);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService streamTimers = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
    private final Map<UUID, Work> active = new ConcurrentHashMap<>();
    private final UUID worker = UUID.randomUUID();
    private final ContextWindow context;
    private final int mergeMillis;
    private final int mergeBytes;
    private final boolean cleanup;
    private final UUID cleanupScope;
    private final Semaphore slots = new Semaphore(8);
    private final ConversationSchema schema;
    private final ConversationStore store;
    private final ModelClient model;
    private final ToolDispatcher dispatcher;
    private final ToolCallParser parser;
    private final RequestContext requests;
    private final SelectedDraftCommand selectedDraft;
    private final ObjectMapper json;
    private final Set<String> owners;

    public ConversationExecutor(ConversationSchema schema, ConversationStore store, ModelClient model,
                                ToolDispatcher dispatcher, ToolCallParser parser, RequestContext requests,
                                SelectedDraftCommand selectedDraft, ObjectMapper json, LocalAccess access, ContextWindow context,
                                @Value("${linkmind.events.merge-millis}") int mergeMillis,
                                @Value("${linkmind.events.merge-bytes}") int mergeBytes,
                                @Value("${linkmind.events.cleanup}") boolean cleanup,
                                @Value("${linkmind.events.cleanup-scope}") String cleanupScope) {
        if (mergeMillis < 0 || mergeMillis > 1000 || mergeBytes < 1 || mergeBytes > 65_536) {
            throw new IllegalArgumentException("Invalid LINKMIND_EVENT_MERGE_MILLIS or LINKMIND_EVENT_MERGE_BYTES");
        }
        this.context = context;
        this.mergeMillis = mergeMillis;
        this.mergeBytes = mergeBytes;
        this.cleanup = cleanup;
        this.cleanupScope = cleanupScope.isBlank() ? null : UUID.fromString(cleanupScope);
        this.schema = schema;
        this.store = store;
        this.model = model;
        this.dispatcher = dispatcher;
        this.parser = parser;
        this.requests = requests;
        this.selectedDraft = selectedDraft;
        this.json = json;
        this.owners = access.owners();
    }

    @Scheduled(fixedDelay = 150)
    void poll() {
        if (owners.isEmpty() || !schema.isReady()) {
            return;
        }
        while (slots.tryAcquire()) {
            Optional<Work> job;
            try {
                // Keep the final execution slot available for foreground chat.
                job = store.claim(owners, worker, slots.availablePermits() > 0);
            } catch (RuntimeException failure) {
                slots.release();
                log.debug("Conversation queue temporarily unavailable ({})", failure.getClass().getSimpleName());
                return;
            }
            if (job.isEmpty()) {
                slots.release();
                return;
            }
            Work work = job.get();
            model.begin(work.turnId());
            active.put(work.turnId(), work);
            workers.execute(() -> {
                try {
                    run(work);
                } catch (RuntimeException failure) {
                    log.error("Could not persist execution for turn {} ({})", work.turnId(), failure.getClass().getSimpleName());
                    try {
                        store.fail(work, "EXECUTION_ERROR");
                    } catch (RuntimeException unavailable) {
                        log.error("Could not save terminal state for turn {} ({})", work.turnId(), unavailable.getClass().getSimpleName());
                    }
                } finally {
                    active.remove(work.turnId());
                    model.end(work.turnId());
                    try {
                        store.release(work, worker);
                    } finally {
                        slots.release();
                    }
                }
            });
        }
    }

    @Scheduled(fixedDelay = 350)
    void maintainWorkers() {
        if (owners.isEmpty() || !schema.isReady()) return;
        for (Work work : active.values()) {
            if (!store.renew(work, worker)) model.cancel(work.turnId());
            else model.steer(work.turnId(), store.steerThrough(work.turnId()));
        }
        for (int batch = 0; batch < 10 && store.interruptOrphan(owners); batch++) {
            // Each orphan is reconciled in its own transaction.
        }
    }

    @Scheduled(fixedDelayString = "${linkmind.events.cleanup-interval-ms}")
    void maintainEvents() {
        if (!schema.isReady()) return;
        store.initializeRetention();
        if (cleanup) {
            for (int batch = 0; batch < 10 && store.pruneEvents(cleanupScope) != 0; batch++) {
                // Each batch advances the replay watermark in the same transaction as its delete.
            }
        }
    }

    private void run(Work work) {
        var budget = new ExecutionBudget(work);
        var exchanges = new HashMap<UUID, Input>();
        var uses = new HashMap<UUID, NativeUse>();
        boolean continuingTools = false;
        for (int decision = 1; decision <= work.settings().maxSteps(); decision++) {
            String budgetStop = budget.stopped();
            if (budgetStop != null) {
                store.fail(work, budgetStop);
                return;
            }
            Optional<Step> next = store.prepare(work, uses);
            if (next.isEmpty()) return;
            Step prepared = next.get();
            String purpose = decision == 1 ? "INITIAL" : continuingTools ? "TOOL_CONTINUATION" : "FOLLOW_UP";
            Attempt attempt;
            try {
                attempt = decideWithFreshSources(work, prepared, exchanges, uses, purpose, decision, budget);
            } catch (ModelFailure stopped) {
                store.fail(work, stopped.getMessage());
                return;
            }
            if (attempt == null) return;
            Step step = attempt.call();
            decision = step.decision();
            Result result = attempt.result();
            UUID replyId = step.assistant().id();
            continuingTools = "TOOL_CALLS".equals(result.reason());
            if (continuingTools) {
                List<ToolCallParser.ParsedCall> calls;
                try {
                    calls = result.calls().stream().map(parser::parse).toList();
                } catch (ModelFailure invalid) {
                    store.fail(work, invalid.getMessage());
                    return;
                }
                var admission = store.saveProposals(work, step, result, calls.stream().map(ToolCallParser.ParsedCall::proposal).toList());
                if (admission == ConversationStore.ProposalAdmission.STOP) return;
                if (admission == ConversationStore.ProposalAdmission.STEERED) {
                    continuingTools = false;
                    continue;
                }
                var batch = dispatcher.dispatch(work, step, calls, budget, workers);
                if (batch.stop() != null) {
                    store.fail(work, batch.stop());
                    return;
                }
                if (batch.closed()) return;
                if (batch.direct()) {
                    String reason = selectedDraft.finishRequestedDraft(work, step, budget);
                    if (store.finish(work, step, reason, result.usage()) == ConversationStore.StepFinish.STOP) return;
                    continuingTools = false;
                    continue;
                }
                var toolResults = batch.results();
                budget.feedback.observe(step, batch);
                var envelopes = requests.results(toolResults);
                exchanges.put(replyId,model.continuation(work.settings(),result,envelopes));
                uses.put(replyId, new NativeUse(step.accessVersion(), true,
                        toolResults.stream().map(ToolProgress::operationId).toList()));
                continue;
            }
            String finishReason = result.reason();
            if ("STOP".equals(finishReason)) finishReason = selectedDraft.finishRequestedDraft(work, step, budget);
            var finished = store.finish(work, step, finishReason, result.usage());
            if (finished == ConversationStore.StepFinish.STOP) return;
            if (finished == ConversationStore.StepFinish.FOLLOW_UP && !result.nativeOutput().isEmpty()) {
                exchanges.put(replyId, new Input(null, null, result.nativeOutput()));
                uses.put(replyId, new NativeUse(step.accessVersion(), false, List.of()));
            }
        }
        store.fail(work, "TURN_STEP_LIMIT");
    }

    private Attempt decideWithFreshSources(Work work, Step prepared, Map<UUID, Input> exchanges, Map<UUID, NativeUse> uses,
                                          String purpose, int decision, ExecutionBudget budget) {
        try {
            return decision(work, prepared, exchanges, purpose, decision, budget);
        } catch (ModelFailure failure) {
            if (!"CONTEXT_CHANGED".equals(failure.getMessage())) throw failure;
            budget.require();
            var fresh = store.prepare(work, uses);
            return fresh.isEmpty() ? null : decision(work, fresh.get(), exchanges, purpose, decision, budget);
        }
    }

    private Attempt decision(Work work, Step step, Map<UUID, Input> exchanges, String purpose, int decision, ExecutionBudget budget) {
        var materials = requests.assemble(work, step, exchanges, purpose);
        var base = materials.base();
        var entries = materials.entries();
        budget.feedback.contribute(step, work.settings().maxSteps() - decision, base);
        var planningStep = decision == work.settings().maxSteps()
                ? step.forDecision(decision, step.definitions().stream().filter(dispatcher::canFinish).toList()) : step;
        var policy = work.settings().context();
        int retries = policy == null ? 0 : policy.overflowRetries();
        for (int retry = 0; retry <= retries; retry++) {
            budget.require();
            boolean overflow = retry > 0;
            Plan plan = context.plan(work, planningStep, base, entries, overflow,
                    (inputs, ids, output) -> summarize(work, step, inputs, ids, output, budget));
            budget.require();
            var admitted = store.startRequest(work, step, overflow ? "RETRY" : purpose, plan.visibleIds(), plan.sourceIds(),
                    plan.summaryId(), plan.tokens(), plan.definitions(), decision);
            if (admitted.isEmpty()) throw new ModelFailure("CONTEXT_CHANGED");
            Step call = admitted.get();
            // Provider previews can echo their inputs. Use the owner-visible projection
            // only before private tool receipts and compacted source material enter the request.
            boolean showReasoning = call.background().facts().isEmpty() && plan.summaryId() == null && call.facts().isEmpty()
                    && work.resumedFrom() == null && plan.inputs().stream().allMatch(input -> input.nativeItems().isEmpty());
            var output = new CallOutput(work, call, showReasoning, budget);
            Result result;
            boolean emitted;
            try {
                result = generate(work, call, plan.inputs(), plan.definitions(), plan.output(), budget,
                        () -> store.accepted(work, admitted.get()), output::reply, output::thought, output);
            } finally {
                emitted = output.flush();
            }
            call = output.call;
            if ("CONTEXT_CHANGED".equals(result.reason())) {
                store.closeRequest(work, call, result);
                throw new ModelFailure("CONTEXT_CHANGED");
            }
            output.reasoning.settle(result.reason());
            store.account(work, call, result, budget.account(result));
            if ("OUTPUT_TRUNCATED".equals(result.reason()) && !emitted && call.decision() < work.settings().maxSteps()
                    && call.facts().stream().anyMatch(fact -> work.turnId().equals(fact.turnId())
                        && dispatcher.committed(work, fact))) {
                store.closeRequest(work, call, result);
                return reportCommittedWork(work,call,plan,budget);
            }
            if ("OUTPUT_TRUNCATED".equals(result.reason()) && !emitted && call.decision() == decision
                    && decision < work.settings().maxSteps() && !budget.retriedContinuation
                    && "TOOL_CONTINUATION".equals(purpose) && !call.operations().isEmpty()) {
                budget.retriedContinuation = true;
                store.closeRequest(work,call,result);
                return decision(work,step,exchanges,"RETRY",decision+1,budget);
            }
            if (result.reason().equals("CONTEXT_FULL") && call.decision() == decision && !emitted && retry < retries && policy.autoCompact()) {
                store.closeRequest(work, call, result);
            } else {
                return new Attempt(call, result);
            }
        }
        throw new ModelFailure("CONTEXT_FULL");
    }

    /** A response can exhaust its output allowance after a write is already durable. Give the
     * owner a read-only report without repeating any action or replaying discarded material. */
    private Attempt reportCommittedWork(Work work, Step step, Plan plan, ExecutionBudget budget) {
        budget.require();
        var inputs = new ArrayList<Input>();
        inputs.add(new Input("system", "The last response reached its output limit before producing a reply. "
                + "Reply in the user's language with a brief account of actual progress and any unfinished parts. "
                + "Use the user's description of the target. Include only confirmed outcomes; omit internal identifiers and speculation."));
        var ids = new ArrayList<UUID>();
        var visible = new HashSet<>(plan.visibleIds());
        for (Message message : step.context()) {
            if (visible.contains(message.id()) && work.turnId().equals(message.turnId()) && "user".equals(message.role())) {
                inputs.add(new Input("user",store.withQuote(message)));
                ids.add(message.id());
            }
        }
        var receipts = step.facts().stream().filter(fact -> work.turnId().equals(fact.turnId())).toList();
        inputs.add(new Input("system", "Operation receipts in this turn, including any partial or pending outcomes: " + json.writeValueAsString(receipts)));
        int tokens = model.estimate(work.choice(),work.settings().forSummary(),inputs,List.of(),plan.output());
        Step call = store.startRequest(work,step,"RETRY",ids,List.of(),null,tokens,List.of(),step.decision()+1)
                .orElseThrow(() -> new ModelFailure("CONTEXT_CHANGED"));
        var output = new CallOutput(work,call,false,budget);
        Result result;
        try {
            result = generate(work,call,inputs,List.of(),plan.output(),budget,() -> store.accepted(work,call),
                    output::reply,null,null);
        } finally {
            output.flush();
        }
        store.account(work,call,result,budget.account(result));
        return new Attempt(call,result);
    }

    private SummaryResult summarize(Work work, Step step, List<Input> inputs, List<UUID> ids, int output,
                                    ExecutionBudget budget) {
        budget.require();
        int tokens = model.estimate(work.choice(), work.settings(), inputs, List.of(), output);
        var admitted = store.startRequest(work, step, "SUMMARY", List.of(), ids, null, tokens, List.of(), 0);
        if (admitted.isEmpty()) throw new ModelFailure("CONTEXT_CHANGED");
        Step call = admitted.get();
        var text = new StringBuilder();
        Result result = generate(work, call, inputs, List.of(), output, budget, () -> store.acceptSummary(work, call), chunk -> {
            text.append(chunk);
            return text.length() <= 100_000;
        }, null, null);
        store.account(work, call, result, budget.account(result));
        store.closeRequest(work, call, result);
        return new SummaryResult(call.number(), result.reason().equals("STOP") ? text.toString() : "");
    }

    private Result generate(Work work, Step call, List<Input> inputs, List<ModelClient.Definition> definitions, int output,
                            ExecutionBudget budget, java.util.function.BooleanSupplier accepted,
                            java.util.function.Predicate<String> delta, ModelClient.Reasoning reasoning,
                            ModelClient.Steering steering) {
        try {
            var settings = reasoning == null ? work.settings().forSummary() : work.settings();
            model.steer(work.turnId(), store.steerThrough(work.turnId()));
            return model.generate(work.turnId(), call.cutoff(), work.choice(), settings, inputs, definitions, output,
                    budget.remaining(), accepted, delta, reasoning,
                    settings.costUsd().signum() == 0 ? steering : null, () -> store.callInputsCurrent(work, call));
        } catch (ModelFailure failure) {
            return Result.failure(failure.getMessage(), null);
        }
    }

    private final class CallOutput implements ModelClient.Steering {
        private final Work work;
        private final boolean showReasoning;
        private final ExecutionBudget budget;
        private Step call;
        private StreamBuffer text;
        private ReasoningPreview reasoning;

        CallOutput(Work work, Step call, boolean showReasoning, ExecutionBudget budget) {
            this.work = work;
            this.showReasoning = showReasoning;
            this.budget = budget;
            reset(call);
        }

        private void reset(Step next) {
            call = next;
            text = new StreamBuffer(streamTimers, mergeMillis, mergeBytes,
                    chunk -> store.delta(work, next, chunk), () -> model.cancel(work.turnId()));
            reasoning = new ReasoningPreview(work, next, showReasoning);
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
            return store.acceptedSocket(work, call);
        }

        @Override
        public ModelClient.SteerBatch inputs(long through) {
            if (call.decision() >= work.settings().maxSteps() || budget.stopped() != null) return null;
            var messages = store.beginNativeSteer(work, call, through);
            if (messages.isEmpty()) return null;
            return requests.steeringInputs(work, call, through, messages);
        }

        @Override
        public boolean canContinue(ModelClient.SteerBatch batch) {
            return store.nativeSteerInputsCurrent(work, call, batch.through(), batch.ids());
        }

        @Override
        public boolean advance(ModelClient.SteerBatch batch, Result prior) {
            flush();
            reasoning.settle("STEERED");
            var next = store.advanceNativeSteer(work, call, batch.through(), batch.ids(), prior);
            if (next.isEmpty()) return false;
            if (prior != null) store.account(work, call, prior, budget.account(prior));
            reset(next.get());
            return true;
        }

        @Override
        public void rejected() {
            store.rejectNativeSteer(work, call);
        }
    }

    private final class ReasoningPreview {
        private final Work work;
        private final Step call;
        private final boolean showText;
        private final Map<String, StreamBuffer> blocks = new LinkedHashMap<>();
        private final Set<String> seen = new java.util.HashSet<>();
        private int remaining = 12_000;
        private int segment;
        private boolean thinking;

        ReasoningPreview(Work work, Step call, boolean showText) {
            this.work = work;
            this.call = call;
            this.showText = showText;
        }

        void accept(String block, String text) {
            String key = segment + ":" + block;
            if (!seen.contains(key)) {
                if (seen.size() >= 16) return;
                seen.add(key);
                if (!store.reasoning(work, call, key, "")) return;
                thinking = true;
            }
            if (!showText || text.isEmpty() || remaining <= 0) return;
            int end = Math.min(remaining, text.length());
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            remaining -= end;
            var buffer = blocks.computeIfAbsent(key, name -> new StreamBuffer(streamTimers, mergeMillis, mergeBytes,
                    chunk -> store.reasoning(work, call, name, chunk), () -> model.cancel(work.turnId())));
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
            if (!seen.isEmpty()) store.settleReasoning(work, call, outcome);
        }
    }

    private record Attempt(Step call, Result result) {}

    @PreDestroy
    void stop() {
        streamTimers.shutdownNow();
        workers.shutdownNow();
    }
}
