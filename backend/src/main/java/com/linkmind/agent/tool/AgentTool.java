package com.linkmind.agent.tool;

import com.linkmind.agent.ExecutionBudget;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;

/** A provider binds the actual definition to its execution policy and handler for one request. */
public record AgentTool(Definition definition, Policy policy, Handler handler, Group group,
                        java.util.function.Predicate<JsonNode> parallelRead, ReadPolicy readPolicy) {
    public AgentTool(Definition definition, Policy policy, Handler handler, Group group,
                     java.util.function.Predicate<JsonNode> parallelRead) {
        this(definition, policy, handler, group, parallelRead, null);
    }

    /** Only stable reads opt in. Polling and mutable reads remain repeatable. */
    public record ReadPolicy(int maxUses, int stalledBatches, Function<JsonNode, List<String>> evidence) {}

    public static AgentTool boundedRead(Definition definition, Handler handler, ReadPolicy limits) {
        return new AgentTool(definition, Policy.PARALLEL, handler, null, null, limits);
    }

    public AgentTool(Definition definition, Policy policy, Handler handler, Group group) {
        this(definition,policy,handler,group,null);
    }
    /** Strict tool contracts declare each field once. Nullable fields are still required. */
    public static Definition define(String name, String description,
                                    Function<String, JsonNode> property, String... fields) {
        var schema = JsonNodeFactory.instance.objectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (var field : fields) {
            properties.set(field, property.apply(field));
            required.add(field);
        }
        return new Definition(name, description, schema, 1);
    }

    AgentTool bind(JsonNode arguments) {
        if (parallelRead == null || !parallelRead.test(arguments)) return this;
        return new AgentTool(definition, Policy.PARALLEL, handler, group);
    }
    public enum Completion { CONTINUE, DIRECT, CLOSED }
    public enum Policy {
        READ, PRIVATE_READ, PARALLEL, WRITE, ALONE, GATE, CLOSE, DIRECT, SUMMARY;

        public boolean read() { return this == READ || this == PRIVATE_READ || parallel() || this == DIRECT; }
        boolean parallel() { return this == PARALLEL || this == SUMMARY; }
        boolean exclusive() { return this == PRIVATE_READ || this == ALONE || this == GATE || completion() != Completion.CONTINUE; }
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
        List<ToolProgress> execute(List<Call> calls, Executor workers);

        /** Only for an admitted segment. Drain started work even if a sibling fails. */
        static <T,R> List<R> ordered(List<T> items, Executor workers, Function<T,R> run) {
            if (items.size() < 2) return items.stream().map(run).toList();
            var pending = new java.util.ArrayList<CompletableFuture<R>>(items.size());
            try {
                for (var item : items) pending.add(CompletableFuture.supplyAsync(() -> run.apply(item), workers));
            } finally {
                CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).join();
            }
            return pending.stream().map(CompletableFuture::join).toList();
        }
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
