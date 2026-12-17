package com.linkmind.agent;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolDispatcher;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Input;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RunFeedbackTest {
    @Test void onlyTheMovingClockIsIgnoredAndOriginalReceiptSurvives() {
        var value = new ObjectMapper().createObjectNode();
        var window = value.putObject("revisionWindow").put("basis", "current").put("from", "a");
        var read = new ToolProgress(null, null, 1, "memory_search", "SUCCEEDED", null, value);
        int first = read.evidenceHash();
        assertEquals("a", value.at("/revisionWindow/from").asString());
        window.put("from", "b");
        assertEquals(first, read.evidenceHash());
        value.putArray("revisions").add("new");
        assertNotEquals(first, read.evidenceHash());
        window.put("basis", "requested");
        int requested = read.evidenceHash();
        window.put("from", "c");
        assertNotEquals(requested, read.evidenceHash());
    }

    private final UUID turn = UUID.randomUUID();
    private final UUID user = UUID.randomUUID();
    private final RunFeedback feedback = new RunFeedback();

    @Test void budgetReservesTheLastObservedRoundOnlyForToolContinuations() {
        assertFalse(feedback.reserveAnswer(177_000, false));
        for (long remaining : List.of(161_000L, 136_000L, 91_000L, 60_000L))
            assertFalse(feedback.reserveAnswer(remaining, true));
        assertTrue(feedback.reserveAnswer(40_000, true));
        assertFalse(feedback.reserveAnswer(35_000, false));
        var fast = new RunFeedback();
        assertFalse(fast.reserveAnswer(42_000, false));
        assertFalse(fast.reserveAnswer(40_000, true));
    }

    private Step step(int n, UUID input, UUID... visible) {
        var message = new Message(input, turn, 1, "user", "question", null, null);
        var assistant = new Message(UUID.randomUUID(), turn, n + 1, "assistant", "", n, null);
        var replies = new HashMap<UUID, Input>();
        for (UUID id : visible) replies.put(id, new Input("assistant", "prior"));
        return new Step(n, n, n, List.of(message), assistant, Turn.Inputs.EMPTY, List.of(), List.of(),
                replies, Map.of(), List.of(), null);
    }

    private void read(Step step, int count) {
        var result = new ToolProgress(UUID.randomUUID(), turn, step.number(), "sample", "SUCCEEDED", null,
                new ObjectMapper().createObjectNode().put("count", count));
        feedback.observe(step, new ToolDispatcher.Batch(List.of(result), null, AgentTool.Completion.CONTINUE, true));
    }

    private int signals(Step step, int remaining) {
        var inputs = new ArrayList<Input>();
        feedback.contribute(step, remaining, inputs);
        return inputs.size();
    }

    @Test void alternatingArgumentsCannotKeepAnUnchangedEvidenceSetAlive() {
        var name = "lookup-" + UUID.randomUUID();
        var tool = AgentTool.boundedRead(null, null, new AgentTool.ReadPolicy(20, 3,
                receipt -> List.of(receipt.get("source").asString())));
        for (int i = 1; i <= 6; i++) {
            var request = new Turn.Proposal("id" + i, name, "args" + i);
            assertNull(feedback.reserve(tool, request));
            var result = new ToolProgress(UUID.randomUUID(), turn, i, name, "SUCCEEDED", null,
                    new ObjectMapper().createObjectNode().put("source", i < 3 ? "a" : "b").put("query", i));
            feedback.observe(step(i, user), new ToolDispatcher.Batch(List.of(result), null,
                    AgentTool.Completion.CONTINUE, true));
            assertEquals(i < 6, feedback.available(name));
        }
        var schema = new ObjectMapper().createObjectNode();
        var closed = new com.linkmind.model.ModelClient.Definition(name, "", schema, 1);
        var other = new com.linkmind.model.ModelClient.Definition("independent", "", schema, 1);
        var next = step(7, user).forDecision(7, List.of(closed, other));
        var hints = new ArrayList<Input>();
        assertEquals(List.of(other), feedback.plan(next, 7, 10, hints).definitions());
        assertTrue(hints.stream().anyMatch(input -> input.content().contains("closed for this turn")));
        assertEquals("TOOL_READ_LIMIT", feedback.reserve(tool, new Turn.Proposal("x", name, "unseen")));
        assertTrue(new RunFeedback().available(name));
    }

    @Test void failedCallsConsumeBudgetButMayRetryWithinIt() {
        var request = new Turn.Proposal("a", "read", "x");
        var tool = AgentTool.boundedRead(null, null, new AgentTool.ReadPolicy(2, 3, r -> List.of()));
        assertNull(feedback.reserve(tool, request));
        feedback.failed(request);
        assertNull(feedback.reserve(tool, new Turn.Proposal("b", "read", "x")));
        assertFalse(feedback.available("read"));
    }

    @Test void progressRequiresUnchangedEvidenceAndInputDespiteMovingMessageCutoff() {
        var first = step(1, user);
        read(first, 2);
        var second = step(2, user, first.assistant().id());
        assertEquals(0, signals(second, 5));
        read(second, 2);
        var third = step(3, user, second.assistant().id());
        assertEquals(1, signals(third, 4));
        assertEquals(0, signals(step(3, user), 4));
        assertEquals(0, signals(step(3, UUID.randomUUID(), second.assistant().id()), 4));
        read(third, 3);
        assertEquals(0, signals(step(4, user, third.assistant().id()), 3));
        assertEquals(1, signals(step(8, user), 0));
    }
}
