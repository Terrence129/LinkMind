package com.linkmind.agent;

import com.linkmind.agent.context.ContextWindow.Plan;
import com.linkmind.agent.context.ContextWindow.SummaryResult;
import com.linkmind.agent.context.ContextWindow;
import com.linkmind.agent.context.RequestContext;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.context.StepContext;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.ModelRequests;
import com.linkmind.conversation.turn.Turn.Exchange;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelClient;
import com.linkmind.model.ModelFailure;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
record ModelStep(InputGuard guard, StepContext contexts, ModelRequests requestsLog,
                 ModelClient model, RequestContext requests, ContextWindow context, StreamBuffer.Settings buffers) {
    Attempt decide(Turn turn, Map<UUID, Exchange> exchanges,
                   String purpose, int decision, ExecutionBudget budget) {
        for (int refresh = 0; ; refresh++) {
            budget.require();
            var prepared = contexts.prepare(turn, exchanges);
            if (prepared.isEmpty()) return null;
            try {
                return decision(turn, prepared.get(), purpose, decision, budget);
            } catch (ModelFailure failure) {
                if (refresh > 0 || !"CONTEXT_CHANGED".equals(failure.getMessage())) throw failure;
            }
        }
    }

    private Attempt decision(Turn turn, Step step, String purpose, int decision, ExecutionBudget budget) {
        var materials = requests.assemble(turn, step, purpose, budget.attachments);
        var base = materials.base();
        var entries = materials.entries();
        // Apply the final-step tool policy to the prompt only. Keep the actual decision number in the journal.
        int limit = turn.settings().maxSteps();
        boolean finish = budget.feedback.reserveAnswer(budget.remaining(), "TOOL_CONTINUATION".equals(purpose));
        var planningStep = budget.feedback.plan(step, finish ? limit : decision, limit, base);
        var policy = turn.settings().context();
        int retries = policy == null ? 0 : policy.overflowRetries();
        for (int retry = 0; ; retry++) {
            budget.require();
            boolean overflow = retry > 0;
            Plan plan = context.plan(turn, planningStep, base, entries, overflow,
                    summary -> summarize(turn, step, summary, budget));
            Attempt attempt = perform(turn,step,plan,overflow ? "RETRY" : purpose,decision,budget,null);
            var call = attempt.call();
            var result = attempt.result();
            if (attempt.emitted()) return attempt;
            if ("OUTPUT_TRUNCATED".equals(result.reason()) && call.decision() < turn.settings().maxSteps()) {
                boolean committed = call.facts().stream().anyMatch(fact -> turn.turnId().equals(fact.turnId())
                        && "SUCCEEDED".equals(fact.state()) && step.declared(fact.tool()).map(t -> !t.policy().read()).orElse(false));
                if (committed) {
                    requestsLog.closeRequest(turn, call, result);
                    var report = context.committedReport(turn, call, plan, entries);
                    return perform(turn, call, report, "RETRY", call.decision() + 1, budget, null);
                }
                if (call.decision() == decision && !budget.retriedContinuation
                        && "TOOL_CONTINUATION".equals(purpose) && !call.operations().isEmpty()) {
                    budget.retriedContinuation = true;
                    requestsLog.closeRequest(turn, call, result);
                    return decision(turn, step, "RETRY", decision + 1, budget);
                }
            }
            if (!"CONTEXT_FULL".equals(result.reason()) || call.decision() != decision
                    || retry >= retries || !policy.autoCompact()) return attempt;
            requestsLog.closeRequest(turn, call, result);
        }
    }

    private SummaryResult summarize(Turn turn, Step step, Plan plan, ExecutionBudget budget) {
        var text = new StringBuilder();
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
            if (previous != null && budget.effects) plan = plan.withoutTools();
            String stage = summarizing || previous == null ? purpose : "RETRY";
            String changed = previous == null ? "CONTEXT_CHANGED" : "MATERIAL_UNAVAILABLE";
            Step call = requestsLog.startRequest(turn, step, stage, plan, decision, previous, delay)
                    .orElseThrow(() -> new ModelFailure(changed));
            Result result;
            boolean emitted = false;
            var boundary = call.audience().protection();
            if (boundary != null) {
                Step selected = call;
                plan.prompt().verifyBeforeSend((uri, sent) -> boundary.allow(selected, uri, sent));
            }
            if (summarizing) {
                summary.setLength(0);
                result = generate(turn, call, plan.prompt(), budget,
                        chunk -> summary.append(chunk).length() <= 100_000, null);
            } else if (boundary != null) {
                // Never persist provider bytes, previews or a native continuation of a local result.
                result = generate(turn, call, plan.prompt(), budget, ignored -> true, null);
                if ("STOP".equals(result.reason())) {
                    if (!requestsLog.localSummary(turn, call, boundary.summary(call)))
                        result = Result.failure("CONTEXT_CHANGED", result.usage());
                    else emitted = true;
                }
                result = new Result(result.reason(), result.usage(), result.calls(),
                        result.calls().isEmpty() ? List.of() : result.nativeOutput(), result.fault());
            } else {
                // Provider previews can echo inputs. Keep private material and tool receipts out of previews.
                boolean preview = !call.hasPrivateContext() && plan.summaryId() == null && call.facts().isEmpty()
                        && turn.resumedFrom() == null && !plan.prompt().hasNativeItems();
                var output = new CallOutput(turn, call, preview, budget);
                try {
                    result = generate(turn, call, plan.prompt(), budget, output::reply, output);
                } finally {
                    emitted = output.flush();
                }
                call = output.call;
                output.settle(result.reason());
            }
            requestsLog.account(turn,call,result,budget.account(result));
            if ("CONTEXT_CHANGED".equals(result.reason())) {
                requestsLog.closeRequest(turn,call,result);
                throw new ModelFailure(changed);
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

    private Result generate(Turn turn, Step call, ModelClient.Prompt prompt,
                            ExecutionBudget budget, java.util.function.Predicate<String> delta, CallOutput output) {
        try {
            return model.generate(turn.turnId(), call.cutoff(), prompt, budget.remaining(),
                    () -> requestsLog.accepted(turn, call, false), delta, output == null ? null : output::thought,
                    turn.settings().costUsd().signum() == 0 ? output : null, () -> guard.modelInputsCurrent(turn, call));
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
        private final Map<String, StreamBuffer> blocks = new LinkedHashMap<>();
        private int remaining;
        private int segment;
        private int blockCount;

        CallOutput(Turn turn, Step call, boolean showReasoning, ExecutionBudget budget) {
            this.turn = turn;
            this.showReasoning = showReasoning;
            this.budget = budget;
            reset(call);
        }

        private void reset(Step next) {
            call = next;
            text = new StreamBuffer(buffers, chunk -> requestsLog.delta(turn, next, chunk), () -> model.cancel(turn.turnId()));
            remaining = showReasoning ? 12_000 : 0;
            segment = blockCount = 0;
        }

        boolean reply(String chunk) {
            if (!blocks.isEmpty()) {
                blocks.values().forEach(StreamBuffer::finish);
                settle("COMPLETED");
                segment++;
            }
            return text.accept(chunk);
        }

        void thought(String block, String chunk) {
            String key = segment + ":" + block;
            var buffer = blocks.get(key);
            if (buffer == null) {
                if (blockCount >= 16 || !requestsLog.reasoning(turn, call, key, "")) return;
                blockCount++;
                Step current = call;
                buffer = new StreamBuffer(buffers, part -> requestsLog.reasoning(turn, current, key, part),
                        () -> model.cancel(turn.turnId()));
                blocks.put(key, buffer);
            }
            if (chunk.isEmpty() || remaining == 0) return;
            int end = Math.min(remaining, chunk.length());
            if (end < chunk.length() && Character.isHighSurrogate(chunk.charAt(end - 1))) end--;
            remaining -= end;
            buffer.accept(chunk.substring(0, end));
        }

        boolean flush() {
            blocks.values().forEach(StreamBuffer::finish);
            return text.finish();
        }

        void settle(String outcome) {
            if (blockCount > 0) requestsLog.settleReasoning(turn, call, outcome);
            blocks.clear();
        }

        @Override
        public boolean initialAccepted() {
            return requestsLog.accepted(turn, call, true);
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
            settle("STEERED");
            if (!pending.stream().map(Message::id).toList().equals(batch.ids())) return false;
            var next = requestsLog.advanceNativeSteer(turn, call, batch.through(), pending, prior,
                    prior == null ? null : budget.account(prior));
            if (next.isEmpty()) return false;
            reset(next.get());
            return true;
        }

        @Override
        public void rejected() {
            requestsLog.rejectNativeSteer(turn, call);
        }
    }

    record Attempt(Step call, Result result, boolean emitted) {}
}
