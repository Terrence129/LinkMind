package com.linkmind.agent.context;

import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** An earlier turn must not become a second summary request or a durable source after a local read. */
public final class GuardedWindow {
    public static ModelClient.Prompt compact(ModelClient client, ObjectMapper json, Turn turn, Turn.Step step,
                                             ModelClient.Input exchange) {
        var old = new Message(UUID.randomUUID(),UUID.randomUUID(),1,"assistant","old-private-marker".repeat(3000),1,null);
        var current = step.context().getFirst();
        var entries = List.of(new ContextWindow.Entry(old,new ModelClient.Input("assistant",old.text()),null),
                new ContextWindow.Entry(current,new ModelClient.Input("user",current.text()),null),
                new ContextWindow.Entry(step.assistant(),exchange,null));
        var plan = new ContextWindow(client,null,json).plan(turn,step,List.of(),entries,false,
                request -> fail("Guarded compaction cannot ask another model to summarize"));
        assertEquals(List.of(current.id(),step.assistant().id()),plan.visibleIds());
        assertTrue(plan.sourceIds().isEmpty());
        assertNull(plan.summaryId());
        return plan.prompt();
    }
    private GuardedWindow() {}
}
