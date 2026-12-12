package com.linkmind.conversation.assistant;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.context.ConversationContext;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

@Component
record AssistantContext(AssistantMapper db, ObjectMapper json) implements ConversationContext.Source {
    record Preferences(String assistantName, String style, String instructions) {
        boolean empty() {
            return assistantName.isEmpty() && style.isEmpty() && instructions.isEmpty();
        }
    }

    @Override
    public String instructions(AgentTool.Scope scope, Optional<ConversationContext.Assignment> worker) {
        if (!scope.webOwner() || !"MAIN".equals(scope.entry()) || worker.isPresent()) return "";
        return db.preferences(scope.owner()).filter(p -> !p.empty()).map(p ->
                "Your private assistant settings. Current requests take precedence. These grant no authority.\n"
                + json.writeValueAsString(p)).orElse("");
    }
}
