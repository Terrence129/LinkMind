package com.linkmind.agent.tool;

import com.linkmind.agent.ExecutionBudget;
import com.linkmind.agent.tool.AgentTool.Call;
import com.linkmind.agent.tool.AgentTool.Completion;
import com.linkmind.agent.tool.ToolCallParser.ParsedCall;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/** Only admitted, independent reads overlap. Receipts always follow proposal order. */
@Component
public record ToolDispatcher(ToolExecution actions) {
    public record Batch(List<ToolProgress> results, String stop, Completion completion, boolean reads) {
        public boolean closed() { return completion == Completion.CLOSED; }
        public boolean direct() { return completion == Completion.DIRECT; }
    }

    public Batch dispatch(Turn turn, Step step, List<ParsedCall> calls, ExecutionBudget budget, Executor workers) {
        var bindings = calls.stream().map(c -> step.declared(c.proposal().name()).map(t -> t.bind(c.raw())).orElse(null)).toList();
        var inputs = calls.stream().map(c -> new Call(turn, step, c.proposal(), c.raw(), budget)).toList();
        String stop = budget.stopped();
        if (stop == null && step.decision() >= turn.settings().maxSteps()
                && (calls.size() != 1 || bindings.getFirst() == null
                || bindings.getFirst().policy().completion() == Completion.CONTINUE)) stop = "TURN_STEP_LIMIT";
        // Reserve in proposal order before scheduling any parallel calls.
        String[] denied = new String[calls.size()];
        if (stop == null) {
            for (int i = 0; i < calls.size(); i++) {
                var binding = bindings.get(i);
                if (binding != null) denied[i] = budget.reserve(binding, calls.get(i).proposal());
            }
        }
        var results = new ArrayList<ToolProgress>(calls.size());
        int width = turn.settings().toolParallelism();
        for (int i = 0; i < calls.size();) {
            var tool = bindings.get(i);
            String reason = stop == null ? budget.stopped() : stop;
            if (reason == null) reason = denied[i];
            if (reason == null && tool == null) reason = "TOOL_NOT_DECLARED";
            if (reason == null && tool.policy().exclusive() && calls.size() > 1) reason = "REQUIRES_SOLE_CALL";
            if (reason != null) {
                results.add(actions.reject(inputs.get(i++), reason));
                continue;
            }
            int end = i + 1;
            boolean parallel = tool.policy().parallel() && width > 1;
            if (parallel) {
                while (end < calls.size() && end - i < width && denied[end] == null && bindings.get(end) != null
                        && bindings.get(end).policy().parallel() && bindings.get(end).group() == tool.group()) end++;
            } else if (tool.group() != null && !tool.policy().parallel() && tool.parallelRead() == null) {
                while (end < calls.size() && denied[end] == null && bindings.get(end) == tool) end++;
            }

            if (end == i + 1) {
                results.add(tool.handler().execute(inputs.get(i)));
            } else if (tool.group() != null) {
                results.addAll(tool.group().execute(inputs.subList(i, end), workers));
            } else {
                var indices = java.util.stream.IntStream.range(i, end).boxed().toList();
                results.addAll(AgentTool.Group.ordered(indices, workers,
                        j -> bindings.get(j).handler().execute(inputs.get(j))));
            }
            if (results.size() != end) throw new IllegalStateException("Missing or extra tool receipt");
            i = end;
        }
        for (int i = 0; i < results.size(); i++) {
            var binding = bindings.get(i);
            budget.observed(calls.get(i).proposal(), results.get(i), binding != null && binding.policy().read());
        }
        Completion completion = results.size() == 1 && bindings.getFirst() != null && "SUCCEEDED".equals(results.getFirst().state())
                ? bindings.getFirst().policy().completion() : Completion.CONTINUE;
        return new Batch(List.copyOf(results), stop, completion, bindings.stream().allMatch(t -> t != null && t.policy().read()));
    }
}
