package com.linkmind.agent.tool;

import com.linkmind.agent.ExecutionBudget;
import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.Turn.Proposal;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelClient.Definition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ToolDispatcherTest {
    private final Turn turn = new Turn(UUID.randomUUID(), UUID.randomUUID(), "owner", null,
            new Settings("", 20, com.linkmind.model.ModelCatalog.Protocol.OPENAI_RESPONSES, false, 2, 60), null);
    private final AgentTool.Scope scope = new AgentTool.Scope(turn, "CHAT", 1, false, true, false);
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger writes = new AtomicInteger();
    private final String name = "record_" + UUID.randomUUID();
    private final Definition definition = new Definition(name, "", json.createObjectNode(), 1);
    private final ToolDispatcher dispatcher = new ToolDispatcher(new ToolExecution(null, null, null) {
        public ToolProgress reject(AgentTool.Call call, String reason) {
            return new ToolProgress(UUID.randomUUID(), turn.turnId(), 1, call.proposal().name(), "SKIPPED", reason, null);
        }
    });

    private Step declare(AgentTool tool) {
        var snapshot = new ToolRegistry(List.of(s -> List.of(tool))).snapshot(scope);
        var audience = new ConversationContext.Snapshot(scope, List.of(), PersonalContext.EMPTY, snapshot);
        return new Step(1, 1, 1, List.of(), null, Turn.Inputs.EMPTY, snapshot.definitions(), List.of(),
                Map.of(), Map.of(), List.of(), audience);
    }

    private ToolCallParser.ParsedCall call(String id, String tool) {
        return new ToolCallParser.ParsedCall(new Proposal(id, tool, "hash"), json.createObjectNode());
    }

    private ToolDispatcher.Batch dispatch(Step step, ToolCallParser.ParsedCall... calls) {
        return dispatcher.dispatch(turn, step, List.of(calls), new ExecutionBudget(turn), Runnable::run);
    }

    private ToolProgress write(AgentTool.Call c) {
        writes.incrementAndGet();
        return new ToolProgress(UUID.randomUUID(), turn.turnId(), 1, name, "SUCCEEDED", null, c.arguments());
    }

    @Test void newHandlersAreBoundToExactlyTheSentDefinitionAndCanCloseTheLastStep() {
        var step = declare(new AgentTool(definition, Policy.CLOSE, this::write));
        var call = call("a", name);
        var changed = new Definition(name, "different", definition.parameters(), 1);
        for (var sent : List.of(List.<Definition>of(), List.of(changed))) {
            var rejected = dispatch(step.forDecision(1, sent), call);
            assertEquals("TOOL_NOT_DECLARED", rejected.results().getFirst().reason());
        }
        assertEquals("TOOL_NOT_DECLARED", dispatch(step, call("b", "unknown")).results().getFirst().reason());
        assertEquals(0, writes.get());
        assertTrue(dispatch(step.forDecision(2, step.definitions()), call).closed());
        assertEquals(1, writes.get());
    }

    @Test void exclusiveWritesRespectTheEntireBatchAndDecisionBudget() {
        var step = declare(new AgentTool(definition, Policy.ALONE, this::write));
        var first = call("a", name);
        var mixed = dispatch(step, first, call("b", name));
        assertEquals(List.of("REQUIRES_SOLE_CALL", "REQUIRES_SOLE_CALL"),
                mixed.results().stream().map(ToolProgress::reason).toList());
        assertEquals("TURN_STEP_LIMIT", dispatch(step.forDecision(2, step.definitions()), first).stop());
        assertEquals(0, writes.get());
        assertFalse(dispatch(step, first).reads());
        assertEquals(1, writes.get());
    }

    @Test void mutatingTheProvidersJsonSchemaCannotChangeWhatWasSent() {
        var schema = json.createObjectNode().put("type", "object");
        var dynamic = new Definition(name, "", schema, 1);
        var step = declare(new AgentTool(dynamic, Policy.WRITE, this::write));
        schema.put("additionalProperties", true);
        assertFalse(step.definitions().getFirst().parameters().has("additionalProperties"));
        assertEquals("TOOL_NOT_DECLARED", dispatch(step, call("a", name)).results().getFirst().reason());
        assertEquals(0, writes.get());
    }

    @Test void privateReadsKeepTheOriginalSchemaAndExcludeWrites() {
        var schema = json.createObjectNode().put("type", "object");
        var read = new AgentTool(new Definition("private", "lookup", schema, 1), Policy.PRIVATE_READ, this::write);
        var write = new AgentTool(definition, Policy.WRITE, this::write);
        var source = new AgentTool(new Definition("source", "", json.createObjectNode(), 1), Policy.SUMMARY, this::write);
        var registry = new ToolRegistry(List.of(s -> List.of(read, write, source))).snapshot(scope).after(List.of("private"));
        assertTrue(registry.summaryTools().isEmpty());
        var sent = registry.definitions();
        assertEquals(List.of(read.definition()), sent);
        assertTrue(registry.declared(name, sent).isEmpty());
        schema.put("additionalProperties", true);
        assertTrue(registry.declared("private", sent).isEmpty());
    }

    @Test void readReservationsFollowProposalOrderAcrossParallelWaves() {
        var limits = new AgentTool.ReadPolicy(3, 2, data -> List.of(data.toString()));
        var step = declare(AgentTool.boundedRead(definition, this::write, limits));
        var calls = java.util.stream.IntStream.range(0, 100).mapToObj(i ->
                new ToolCallParser.ParsedCall(new Proposal("call-" + i, name, "key-" + (i / 2)),
                        json.createObjectNode().put("n", i / 2))).toList();
        var budget = new ExecutionBudget(turn);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var results = dispatcher.dispatch(turn, step, calls, budget, pool).results();
            assertEquals(100, results.size());
            assertEquals("DUPLICATE_READ", results.get(1).reason());
            assertEquals("TOOL_READ_LIMIT", results.getLast().reason());
            assertEquals(List.of(0, 1, 2), results.stream().filter(r -> r.receipt() != null)
                    .map(r -> r.receipt().get("n").asInt()).toList());
            assertEquals("TOOL_READ_LIMIT", dispatcher.dispatch(turn, step, List.of(call("next", name)),
                    budget, pool).results().getFirst().reason());
            assertEquals(3, writes.get());
        }
    }

    @Test void admittedCallsShareWorkersAndSettleInProposalOrder() {
        assertEquals(List.of(1),AgentTool.Group.ordered(List.of(1),r -> fail("single call was scheduled"),n -> n));
        var second = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var out = AgentTool.Group.ordered(List.of(1,2), workers, n -> {
                if (n == 2) second.countDown();
                else assertDoesNotThrow(() -> assertTrue(second.await(2,java.util.concurrent.TimeUnit.SECONDS)));
                return n;
            });
            assertEquals(List.of(1,2),out);
            assertThrows(java.util.concurrent.CompletionException.class, () ->
                    AgentTool.Group.ordered(List.of(1,2), workers, n -> {
                        if (n == 1) throw new IllegalStateException();
                        return writes.incrementAndGet();
                    }));
            assertEquals(1,writes.get());
        }
    }

    @Test void adjacentCallsOnlyAreGroupedAndAnUnknownCallNeverFallsThrough() {
        var batches = new AtomicInteger();
        var step = declare(new AgentTool(definition, Policy.WRITE, this::write, (calls, workers) -> {
            batches.incrementAndGet();
            return calls.stream().map(this::write).toList();
        }));
        var batch = dispatch(step, call("a", name), call("b", name), call("c", "unknown"), call("d", name));
        assertEquals(List.of("SUCCEEDED", "SUCCEEDED", "SKIPPED", "SUCCEEDED"),
                batch.results().stream().map(ToolProgress::state).toList());
        assertEquals(1, batches.get());
        assertEquals(3, writes.get());
    }
}
