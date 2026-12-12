package com.linkmind.agent;

import com.linkmind.conversation.ConversationStore.NativeUse;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.conversation.ConversationStore;
import com.linkmind.model.ModelClient.Input;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelClient;
import com.linkmind.model.ModelFailure;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

@Component
record ConversationExecutor(ConversationStore store, ModelStep steps, ModelClient model,
                            ToolCallParser parser, ToolDispatcher dispatcher, RequestContext requests,
                            ReplyCommand replyCommand) {
    /** Finalize an explicit UI command only after a complete answer. */
    interface ReplyCommand {
        String finish(Work work, Step step, ExecutionBudget budget);
    }

    void run(Work work, Executor workers) {
        var budget = new ExecutionBudget(work);
        var exchanges = new HashMap<UUID, Input>();
        var uses = new HashMap<UUID, NativeUse>();
        String purpose = "INITIAL";
        try {
            for (int decision = 1; decision <= work.settings().maxSteps(); decision++) {
                var attempt = steps.decide(work, exchanges, uses, purpose, decision, budget);
                if (attempt == null) return;
                Step step = attempt.call();
                decision = step.decision();
                Result result = attempt.result();
                UUID replyId = step.assistant().id();
                purpose = "FOLLOW_UP";
                String finishReason = result.reason();
                boolean tools = "TOOL_CALLS".equals(finishReason);
                if (tools) {
                    var calls = result.calls().stream().map(parser::parse).toList();
                    var admission = store.saveProposals(work, step, result, calls.stream().map(ToolCallParser.ParsedCall::proposal).toList());
                    if (admission == ConversationStore.ProposalAdmission.STOP) return;
                    if (admission == ConversationStore.ProposalAdmission.STEERED) continue;
                    var batch = dispatcher.dispatch(work, step, calls, budget, workers);
                    if (batch.stop() != null) throw new ModelFailure(batch.stop());
                    if (batch.closed()) return;
                    if (!batch.direct()) {
                        purpose = "TOOL_CONTINUATION";
                        var toolResults = batch.results();
                        budget.feedback.observe(step, batch);
                        var envelopes = requests.results(toolResults);
                        exchanges.put(replyId, model.continuation(work.settings(), result, envelopes));
                        uses.put(replyId, new NativeUse(step.accessVersion(), true,
                                toolResults.stream().map(ToolProgress::operationId).toList()));
                        continue;
                    }
                    finishReason = "STOP";
                }
                if ("STOP".equals(finishReason)) finishReason = replyCommand.finish(work, step, budget);
                var finished = store.finish(work, step, finishReason, result.usage());
                if (finished == ConversationStore.StepFinish.STOP) return;
                if (!tools && finished == ConversationStore.StepFinish.FOLLOW_UP && !result.nativeOutput().isEmpty()) {
                    exchanges.put(replyId, new Input(null, null, result.nativeOutput()));
                    uses.put(replyId, new NativeUse(step.accessVersion(), false, List.of()));
                }
            }
            store.fail(work, "TURN_STEP_LIMIT");
        } catch (ModelFailure failure) {
            store.fail(work, failure.getMessage());
        }
    }
}
