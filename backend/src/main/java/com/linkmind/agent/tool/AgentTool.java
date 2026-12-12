package com.linkmind.agent.tool;

import com.linkmind.agent.ExecutionBudget;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/** A provider binds the actual definition to its execution policy and handler for one request. */
public record AgentTool(Definition definition, Policy policy, Handler handler, Group group,
                        java.util.function.Predicate<JsonNode> parallelRead) {
    public AgentTool(Definition definition, Policy policy, Handler handler, Group group) {
        this(definition,policy,handler,group,null);
    }
    AgentTool bind(JsonNode arguments) {
        if (parallelRead == null || !parallelRead.test(arguments)) return this;
        return new AgentTool(definition, Policy.PARALLEL, handler, group);
    }
    public enum Completion { CONTINUE, DIRECT, CLOSED }
    public enum Policy {
        READ, PRIVATE_READ, PARALLEL, WRITE, ALONE, CLOSE, DIRECT, SUMMARY;

        public boolean read() { return this == READ || this == PRIVATE_READ || parallel() || this == DIRECT; }
        boolean parallel() { return this == PARALLEL || this == SUMMARY; }
        boolean exclusive() { return this == PRIVATE_READ || this == ALONE || completion() != Completion.CONTINUE; }
        public Completion completion() {
            return this == DIRECT ? Completion.DIRECT : this == CLOSE ? Completion.CLOSED : Completion.CONTINUE;
        }
    }

    public record Scope(Turn turn, String entry, long grantVersion, boolean ownerIngress, boolean allowed, boolean queued) {
        public String owner() { return turn.owner(); }
        public UUID conversationId() { return turn.conversationId(); }
        public Choice choice() { return turn.choice(); }
        public boolean webOwner() { return !ownerIngress && personal(); }
        public boolean personal() { return "MAIN".equals(entry) || "CHAT".equals(entry); }
    }
    public record Outcome(String state, String reason, JsonNode receipt) {}
    public interface Provider {
        List<AgentTool> tools(Scope scope);
    }
    /** Cross-turn reuse requires explicit opt-in by the owner of the receipt. */
    public interface History {
        boolean inheritable(String owner, String name);
    }
    public record Call(Turn turn, Step step, Turn.Proposal proposal, JsonNode arguments, ExecutionBudget budget) {
        public String id() { return proposal.id(); }
    }
    public interface Handler {
        ToolProgress execute(Call call);
    }
    public interface Group {
        List<ToolProgress> execute(Turn turn, Step step, List<Call> calls, ExecutionBudget budget);
    }
    public interface Local {
        ToolProgress execute(Turn turn, Step step, String callId, JsonNode arguments, Supplier<String> stop);
    }
    public AgentTool(Definition definition, Policy policy, Handler handler) {
        this(definition, policy, handler, null);
    }
    public static AgentTool local(Definition definition, Policy policy, Local action) {
        return new AgentTool(definition, policy, c ->
                action.execute(c.turn(), c.step(), c.id(), c.arguments(), c.budget()::stopped));
    }
}
