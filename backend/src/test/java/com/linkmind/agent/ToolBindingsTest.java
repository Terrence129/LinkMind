package com.linkmind.agent;

import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.conversation.ConversationStore.Proposal;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.model.ModelClient.Definition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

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
        assertTrue(bindings.isWrite(null,name));
        assertEquals(args,bindings.execute(null,null,call,null,null).receipt());
        assertFalse(bindings.batchable(call));
        var ambiguous = new ToolBindings(null,null,List.of(capability,capability));
        assertThrows(IllegalStateException.class,() -> ambiguous.policy(name));
    }
}
