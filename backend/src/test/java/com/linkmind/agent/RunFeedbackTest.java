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
import java.util.Set;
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

    private Step step(int n, UUID input, UUID... visible) {
        var message = new Message(input, turn, 1, "user", "question", null, null);
        var assistant = new Message(UUID.randomUUID(), turn, n + 1, "assistant", "", n, null);
        return new Step(n, n, n, List.of(message), assistant, Turn.Inputs.EMPTY, List.of(), 1, List.of(),
                Set.of(visible), Set.of(), List.of(), null);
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
