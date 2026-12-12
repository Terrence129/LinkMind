package com.linkmind.agent;

import com.linkmind.agent.context.RequestContext;
import com.linkmind.agent.tool.ToolCallParser;
import com.linkmind.agent.tool.ToolDispatcher;
import com.linkmind.conversation.turn.Turn.NativeUse;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnCompletion;
import com.linkmind.conversation.turn.TurnQueue;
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
record ConversationExecutor(TurnQueue queue, TurnCompletion completion, ModelStep steps, ModelClient model,
                            ToolCallParser parser, ToolDispatcher dispatcher, RequestContext requests,
                            List<ReplyCommand> commands) {
    void run(Turn turn, Executor workers) {
        var budget = new ExecutionBudget(turn);
        var exchanges = new HashMap<UUID, Input>();
        var uses = new HashMap<UUID, NativeUse>();
        String purpose = "INITIAL";
        try {
            for (int decision = 1; decision <= turn.settings().maxSteps(); decision++) {
                long preparing=System.nanoTime();
                var attempt = steps.decide(turn, exchanges, uses, purpose, decision, budget);
                if (attempt == null) return;
                Step step = attempt.call();
                org.slf4j.LoggerFactory.getLogger(ConversationExecutor.class).debug(
                        "turn={} step={} decisionMs={}",turn.turnId(),step.number(),(System.nanoTime()-preparing)/1000000);
                decision = step.decision();
                Result result = attempt.result();
                UUID replyId = step.assistant().id();
                purpose = "FOLLOW_UP";
                String finishReason = result.reason();
                boolean tools = "TOOL_CALLS".equals(finishReason);
                if (tools) {
                    var calls = result.calls().stream().map(parser::parse).toList();
                    var admission = completion.saveProposals(turn, step, result, calls.stream().map(ToolCallParser.ParsedCall::proposal).toList());
                    if (admission == Turn.ProposalAdmission.STOP) return;
                    if (admission == Turn.ProposalAdmission.STEERED) continue;
                    var batch = dispatcher.dispatch(turn, step, calls, budget, workers);
                    if (batch.stop() != null) throw new ModelFailure(batch.stop());
                    if (batch.closed()) return;
                    if (!batch.direct()) {
                        if (!batch.reads()) turn = queue.refreshRecovery(turn);
                        purpose = "TOOL_CONTINUATION";
                        var toolResults = batch.results();
                        budget.feedback.observe(step, batch);
                        var envelopes = requests.results(toolResults);
                        exchanges.put(replyId, model.continuation(turn.settings(), result, envelopes));
                        uses.put(replyId, new NativeUse(step.accessVersion(), true,
                                toolResults.stream().map(ToolProgress::operationId).toList()));
                        continue;
                    }
                    finishReason = "STOP";
                }
                for (var command : commands) {
                    if (!"STOP".equals(finishReason)) break;
                    finishReason = command.finish(turn, step, budget);
                }
                var finished = completion.finish(turn, step, finishReason, result.usage());
                if (finished == Turn.StepFinish.STOP) return;
                if (!tools && finished == Turn.StepFinish.FOLLOW_UP && !result.nativeOutput().isEmpty()) {
                    exchanges.put(replyId, new Input(null, null, result.nativeOutput()));
                    uses.put(replyId, new NativeUse(step.accessVersion(), false, List.of()));
                }
            }
            queue.fail(turn, "TURN_STEP_LIMIT");
        } catch (ModelFailure failure) {
            queue.fail(turn, failure.getMessage());
        }
    }
}
