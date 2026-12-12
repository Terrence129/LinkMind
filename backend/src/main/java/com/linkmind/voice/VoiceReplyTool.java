package com.linkmind.voice;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;

/** A turn-scoped presentation request. It cannot send, select a recipient or expose a voice id. */
@Component
record VoiceReplyTool(VoiceService voices, ToolExecution tools, ObjectMapper json) implements AgentTool.Provider {
    @Override public List<AgentTool> tools(AgentTool.Scope scope) {
        if (!scope.personal() && !"EXTERNAL".equals(scope.entry()) || !voices.enabled(scope.owner())) return List.of();
        var definition = new Definition("reply_format","""
                Choose the medium for this turn's final reply when the user specifies one or leaves it to you.
                VOICE is a playable voice note. BOTH also includes text. Allow multiple notes only with permission.
                This does not send anything, modify preferences or choose a recipient. Provide the actual answer normally.
                Existing reply permissions and owner settings still apply.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"properties":{
                "mode":{"type":"string","enum":["TEXT","VOICE","BOTH"]},"allowSplit":{"type":"boolean"}},
                "required":["mode","allowSplit"]}
                """),1);
        return List.of(new AgentTool(definition,AgentTool.Policy.READ,call->{
            var args=call.arguments();
            String mode=args.path("mode").asString("");
            boolean valid=args.isObject() && args.size()==2 && Set.of("TEXT","VOICE","BOTH").contains(mode)
                    && args.path("allowSplit").isBoolean();
            var permission=tools.authorizeTool(call.turn(),call.step(),call.id(),definition,false,valid,
                    call.budget().stopped(),()->voices.enabled(scope.owner()));
            if (!permission.acquired()) return permission.progress();
            var receipt=json.createObjectNode().put("mode",mode).put("personal",scope.personal())
                    .put("split",scope.personal() && args.path("allowSplit").asBoolean(false));
            return tools.settleTool(call.turn(),call.id(),new AgentTool.Outcome("SUCCEEDED",null,receipt),
                    ()->voices.enabled(scope.owner()));
        }));
    }
}
