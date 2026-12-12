package com.linkmind.agent;

import com.linkmind.agent.ToolCallParser.ParsedCall;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Only admitted, independent reads overlap. Receipts always follow proposal order. */
@Component
record ToolDispatcher(ToolBindings tools) {
    enum Completion { CONTINUE, DIRECT, CLOSED }
    record Policy(boolean read, boolean parallel, boolean exclusive, Completion completion) {
        static final Policy READ = new Policy(true, false, false, Completion.CONTINUE);
        static final Policy PARALLEL = new Policy(true, true, false, Completion.CONTINUE);
        static final Policy WRITE = new Policy(false, false, false, Completion.CONTINUE);
        static final Policy ALONE = new Policy(false, false, true, Completion.CONTINUE);
        static final Policy CLOSE = new Policy(false, false, true, Completion.CLOSED);
        static final Policy DIRECT = new Policy(true, false, true, Completion.DIRECT);
    }
    record Batch(List<ToolProgress> results, String stop, Completion completion, boolean reads) {
        boolean closed() { return completion == Completion.CLOSED; }
        boolean direct() { return completion == Completion.DIRECT; }
    }

    boolean canFinish(Definition definition) {
        return tools.policy(definition.name()).completion() != Completion.CONTINUE;
    }

    boolean committed(Work work, ToolProgress result) {
        return "SUCCEEDED".equals(result.state()) && tools.isWrite(work, result.tool());
    }

    Batch dispatch(Work work, Step step, List<ParsedCall> calls, ExecutionBudget budget, Executor workers) {
        var policies = calls.stream().map(c -> tools.policy(work, c.proposal().name())).toList();
        String stop = budget.stopped();
        if (stop == null && step.decision() >= work.settings().maxSteps()
                && (calls.size() != 1 || policies.getFirst().completion() == Completion.CONTINUE)) {
            stop = "TURN_STEP_LIMIT";
        }
        var results = new ArrayList<ToolProgress>();
        int width = work.settings().toolParallelism();
        for (int i = 0; i < calls.size();) {
            Policy policy = policies.get(i);
            ParsedCall call = calls.get(i);
            String reason = stop;
            if (reason == null && policy.exclusive() && calls.size() > 1) reason = "REQUIRES_SOLE_CALL";
            if (reason == null && policy.parallel() && width > 1) {
                var group = new ArrayList<CompletableFuture<ToolProgress>>();
                do {
                    ParsedCall next = calls.get(i++);
                    group.add(CompletableFuture.supplyAsync(() -> tools.execute(work, step, next, budget, null), workers));
                } while (i < calls.size() && group.size() < width && policies.get(i).parallel());
                CompletableFuture.allOf(group.toArray(CompletableFuture[]::new)).join();
                group.forEach(f -> results.add(f.join()));
                continue;
            }
            if (reason == null && tools.batchable(call)) {
                int end = i + 1;
                while (end < calls.size() && call.proposal().name().equals(calls.get(end).proposal().name())) end++;
                if (end > i + 1) {
                    results.addAll(tools.executeTogether(work, step, calls.subList(i, end), budget));
                    i = end;
                    continue;
                }
            }
            results.add(tools.execute(work, step, call, budget, reason));
            i++;
        }
        Completion completion = results.size() == 1 && "SUCCEEDED".equals(results.getFirst().state())
                ? policies.getFirst().completion() : Completion.CONTINUE;
        return new Batch(List.copyOf(results), stop, completion, policies.stream().allMatch(Policy::read));
    }
}
