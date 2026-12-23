package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static com.linkmind.conversation.turn.TurnJournal.redacted;

@Service
public class ToolExecution {
    private final ConversationMapper mapper;
    private final TurnJournal journal;
    private final InputGuard guard;

    public ToolExecution(ConversationMapper mapper, TurnJournal journal, InputGuard guard) {
        this.mapper = mapper;
        this.journal = journal;
        this.guard = guard;
    }

    @org.springframework.context.annotation.Bean
    static AgentTool.Provider localCapabilities(List<LocalTool> local, ToolExecution actions) {
        return scope -> local.stream().filter(t -> t.available(scope))
                .map(t -> new AgentTool(t.definition(scope), policy(t), c -> actions.executeLocal(t, c)))
                .sorted(java.util.Comparator.comparing(t -> t.definition().name())).toList();
    }

    private static AgentTool.Policy policy(LocalTool tool) {
        if (!(tool instanceof LocalReadTool read)) return AgentTool.Policy.ALONE;
        return read.transientReceipt() ? AgentTool.Policy.PRIVATE_READ : AgentTool.Policy.READ;
    }

    @Transactional
    public ToolProgress reject(AgentTool.Call call, String reason) {
        journal.lock(call.turn().conversationId());
        var row = mapper.findTool(call.turn().turnId(), call.id()).orElseThrow();
        return "PROPOSED".equals(row.state()) ? journal.settle(row, new Outcome("SKIPPED", reason, null)) : redacted(row, reason);
    }

    public record Dispatch(ToolProgress progress, boolean acquired) {}

    private boolean unavailable(ToolRow row, AgentTool.Scope scope) {
        return journal.protects(row.tool()) && (!scope.allowed() || !scope.webOwner());
    }

    @Transactional
    public Dispatch authorizeTool(Turn work, Step step, String callId, Definition definition, boolean write,
                                      boolean validArguments, String budgetStop) {
        return authorizeTool(work, step, callId, definition, write, validArguments, budgetStop, null);
    }

    /** Check provider grants under their resource lock before locking the session. */
    @Transactional
    public Dispatch authorizeTool(Turn work, Step step, String callId, Definition definition, boolean write,
                                  boolean validArguments, String budgetStop, java.util.function.BooleanSupplier authorized) {
        boolean granted = authorized == null || authorized.getAsBoolean();
        guard.lockToolScope(work);
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        var live = mapper.turnAccess(work);
        String denial = budgetStop != null ? budgetStop : guard.checkTool(work, step, row, live, write,
                () -> guard.materialsCurrent(work, step));
        if (!granted || live == null || authorized == null && !live.allowed() || unavailable(row, live.scope(work)))
            denial = "TOOL_ACCESS_CHANGED";
        if (denial == null && (!row.tool().equals(definition.name()) || !step.definitions().contains(definition))) denial = "TOOL_NOT_DECLARED";
        if (!"PROPOSED".equals(row.state()))
            return new Dispatch(denial == null ? journal.progress(row) : redacted(row, denial), false);
        if (denial == null && !validArguments) denial = "TOOL_ARGUMENTS";
        if (denial == null && write && mapper.hasPriorEffect(work.conversationId(), row)) denial = "TOOL_ALREADY_DISPATCHED";
        if (denial != null) return new Dispatch(journal.settle(row, new Outcome("SKIPPED", denial, null)), false);
        ToolProgress progress = journal.progress(mapper.dispatchTool(row.operationId()).orElseThrow());
        journal.appendEvent(work.turnId(), "tool", progress);
        return new Dispatch(progress, true);
    }

    @Transactional
    public ToolProgress settleTool(Turn work, String callId, Outcome outcome) {
        return settleTool(work, callId, outcome, null);
    }

    @Transactional
    public ToolProgress settleTool(Turn work, String callId, Outcome outcome, java.util.function.BooleanSupplier authorized) {
        boolean granted = authorized != null && authorized.getAsBoolean();
        journal.lock(work.conversationId());
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        ToolProgress result = journal.settle(row, outcome);
        var access = mapper.toolAccess(work.conversationId());
        return (authorized == null ? access.allowed() : granted) && access.version() == row.accessVersion() ? result : redacted(row, "TOOL_ACCESS_CHANGED");
    }

    @Transactional
    public ToolProgress executeLocal(LocalTool tool, AgentTool.Call input) {
        var work = input.turn();
        var step = input.step();
        var call = input.proposal();
        // Resolve only the lock order before locking. Recheck the whole definition under lock.
        boolean write = !(tool instanceof LocalReadTool);
        if (write) {
            tool.lockResource(work.owner());
            guard.lockToolScope(work);
        } else {
            journal.lock(work.conversationId());
        }
        var row = mapper.findTool(work.turnId(), call.id()).orElseThrow();
        var live = mapper.turnAccess(work);
        String denial = input.budget().stopped();
        if (denial == null) denial = guard.checkTool(work, step, row, live, write, () -> guard.materialsCurrent(work, step));
        var scope = live == null ? null : live.scope(work);
        if (!row.tool().equals(call.name()) || !row.argumentHash().equals(call.fingerprint())) denial = "TOOL_CALL_CONFLICT";
        if (denial == null && (unavailable(row, scope) || !tool.available(scope))) denial = "TOOL_ACCESS_CHANGED";
        if (denial == null) {
            var definition = tool.definition(scope);
            if (!row.tool().equals(definition.name()) || !step.definitions().contains(definition))
                denial = "TOOL_ACCESS_CHANGED";
        }
        if (!"PROPOSED".equals(row.state())) return denial == null ? journal.progress(row) : redacted(row, denial);
        if (denial != null) return journal.settle(row, new Outcome("SKIPPED", denial, null));
        var outcome = tool.execute(scope, work, step.number(), row.operationId(), input.arguments());
        // Non-retained model evidence and a protected direct result are separate permissions.
        if (tool instanceof LocalReadTool read && !read.retainReceipt() && outcome.receipt() != null
                && !journal.protects(row.tool())) {
            var saved = journal.settle(row, new Outcome(outcome.state(), outcome.reason(), null));
            return new ToolProgress(saved.operationId(), saved.turnId(), saved.step(), saved.tool(),
                    saved.state(), saved.reason(), outcome.receipt());
        }
        return journal.settle(row, outcome);
    }
}
