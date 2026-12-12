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
import java.util.concurrent.CompletableFuture;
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
        var results = new ArrayList<ToolProgress>();
        int width = turn.settings().toolParallelism();
        for (int i = 0; i < calls.size();) {
            var tool = bindings.get(i);
            String reason = stop == null ? budget.stopped() : stop;
            if (reason == null && tool == null) reason = "TOOL_NOT_DECLARED";
            if (reason == null && tool.policy().exclusive() && calls.size() > 1) reason = "REQUIRES_SOLE_CALL";
            if (reason != null) {
                results.add(actions.reject(inputs.get(i++), reason));
                continue;
            }
            if (tool.policy().parallel() && width > 1) {
                // A provider may amortize admission and settlement of a bounded, read-only segment.
                if (tool.group()!=null) {
                    int end=i+1;
                    while (end<calls.size() && end-i<width && bindings.get(end)!=null
                            && bindings.get(end).policy().parallel() && bindings.get(end).group()==tool.group()) end++;
                    results.addAll(tool.group().execute(turn,step,inputs.subList(i,end),budget));
                    i=end;
                    continue;
                }
                var group = new ArrayList<CompletableFuture<ToolProgress>>();
                do {
                    var handler = bindings.get(i).handler();
                    var next = inputs.get(i++);
                    group.add(CompletableFuture.supplyAsync(() -> handler.execute(next), workers));
                } while (i < calls.size() && group.size() < width && bindings.get(i) != null
                        && bindings.get(i).policy().parallel() && bindings.get(i).group()==null);
                CompletableFuture.allOf(group.toArray(CompletableFuture[]::new)).join();
                group.forEach(f -> results.add(f.join()));
                continue;
            }
            if (tool.group() != null && !tool.policy().parallel() && tool.parallelRead()==null) {
                int end = i + 1;
                while (end < calls.size() && bindings.get(end) == tool) end++;
                if (end > i + 1) {
                    results.addAll(tool.group().execute(turn, step, inputs.subList(i, end), budget));
                    i = end;
                    continue;
                }
            }
            results.add(tool.handler().execute(inputs.get(i++)));
        }
        for (int index=0; index<results.size(); index++) {
            var binding = bindings.get(index);
            var result = results.get(index);
            budget.observed(result, binding != null && binding.policy().read());
        }
        Completion completion = results.size() == 1 && bindings.getFirst() != null && "SUCCEEDED".equals(results.getFirst().state())
                ? bindings.getFirst().policy().completion() : Completion.CONTINUE;
        return new Batch(List.copyOf(results), stop, completion, bindings.stream().allMatch(t -> t != null && t.policy().read()));
    }
}
