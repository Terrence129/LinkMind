package com.linkmind.agent;

import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.conversation.ConversationStore.Proposal;
import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelClient.Definition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ToolBindingsTest {
    @Test void aNewWriteBindingSuppliesBothInvocationAndCompletionWithoutDispatcherChanges() {
        String name = "archive_" + UUID.randomUUID();
        var json = new ObjectMapper();
        var args = json.createObjectNode().put("label","synthetic");
        var call = new ToolCallParser.ParsedCall(new Proposal("call",name,"hash"),args);
        var capability = new ToolCapability(name::equals,Policy.CLOSE,(work,step,parsed,budget,stop) ->
                new ToolProgress(UUID.randomUUID(),null,1,parsed.proposal().name(),"SUCCEEDED",null,parsed.raw()));
        var bindings = new ToolBindings(null,null,List.of(capability));
        assertTrue(new ToolDispatcher(bindings).canFinish(new Definition(name,"",args,1)));
        assertFalse(new ToolDispatcher(bindings).canFinish(new Definition("other","",args,1)));
        var resolved = bindings.registered(name).orElseThrow();
        assertSame(Policy.CLOSE, resolved.policy());
        assertEquals(args,resolved.handler().execute(null,null,call,null,null).receipt());
        assertNull(resolved.group());
        var ambiguous = new ToolBindings(null,null,List.of(capability,capability));
        assertThrows(IllegalStateException.class,() -> ambiguous.registered(name));
    }

    @Test void exclusiveWritesRespectTheEntireBatchAndDecisionBudget() {
        var settings = new Settings("", 20, null, false, 2, 60);
        var work = new Work(UUID.randomUUID(), UUID.randomUUID(), "owner", null, settings, null);
        var args = new ObjectMapper().createObjectNode();
        var writes = new AtomicInteger();
        var resolutions = new AtomicInteger();
        String name = "record_" + UUID.randomUUID();
        var capability = ToolCapability.local(name::equals, ignored -> {
            resolutions.incrementAndGet();
            return Policy.ALONE;
        }, (w, step, id, input, stop) -> {
            String reason = stop.get();
            if (reason == null) writes.incrementAndGet();
            return new ToolProgress(UUID.randomUUID(), w.turnId(), step.number(), name,
                    reason == null ? "SUCCEEDED" : "SKIPPED", reason, null);
        });
        var dispatcher = new ToolDispatcher(new ToolBindings(null, null, List.of(capability)));
        var first = new ToolCallParser.ParsedCall(new Proposal("a", name, "hash"), args);
        var second = new ToolCallParser.ParsedCall(new Proposal("b", name, "hash"), args);
        var step = new Step(1, 1, 1, List.of(), null, "[]", List.of(), 1, List.of(),
                Set.of(), Set.of(), List.of(), Set.of(), null);
        var budget = new ExecutionBudget(work);
        var mixed = dispatcher.dispatch(work, step, List.of(first, second), budget, Runnable::run);
        assertEquals(List.of("REQUIRES_SOLE_CALL", "REQUIRES_SOLE_CALL"),
                mixed.results().stream().map(ToolProgress::reason).toList());
        var last = dispatcher.dispatch(work, step.forDecision(2, List.of()), List.of(first), budget, Runnable::run);
        assertEquals("TURN_STEP_LIMIT", last.stop());
        assertEquals(0, writes.get());
        var accepted = dispatcher.dispatch(work, step, List.of(first), budget, Runnable::run);
        assertEquals(1, writes.get());
        assertFalse(accepted.reads());
        assertEquals(4, resolutions.get());
    }
}
