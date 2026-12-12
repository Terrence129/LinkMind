package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;

@Component
record ResumeTurn(ConversationMapper mapper, ChannelMapper channel, ObjectMapper json) implements LocalTool {
    public Definition definition() {
        return new Definition("resume_turn","Resume an interrupted request only when the owner asks to continue. "
                + "Choose a marked interrupted turnId. Ask if ambiguous. Call alone once per requested source before actions. May follow search_activity. "
                + "The next step can use verified results. Never repeat an uncertain action.",
                json.readTree("""
                        {"type":"object","properties":{"turnId":{"type":"string"}},"required":["turnId"],
                         "additionalProperties":false}
                        """),2);
    }

    public boolean available(Scope scope) {
        return scope.personal() && !mapper.recoveryCandidates(scope.turn().turnId()).isEmpty()
                && (scope.turn().resumedFrom()==null || mapper.listTurnTools(scope.turn().turnId()).stream()
                    .anyMatch(row -> "resume_turn".equals(row.tool()) && "SUCCEEDED".equals(row.state())));
    }

    public Outcome execute(Scope scope, Turn work, int step, UUID operation, JsonNode args) {
        if (args.isObject() && args.size()==1 && mapper.listTurnTools(work.turnId()).stream()
                .allMatch(row -> row.operationId().equals(operation) || ActivitySearch.NAME.equals(row.tool())
                        || ("resume_turn".equals(row.tool()) && "SUCCEEDED".equals(row.state())))) {
            for (UUID source : mapper.recoveryCandidates(work.turnId())) {
                if (!source.toString().equals(args.path("turnId").asString(""))) continue;
                if (!channel.replyMemoryCurrent(source)) break;
                // The conversation lock serializes these links with Web recovery and other requests.
                if (work.resumedFrom()==null) mapper.setRecovery(work.turnId(),source);
                else mapper.saveRecoveryOperation(work.conversationId(),operation,source,work.turnId());
                return new Outcome("SUCCEEDED",null,json.createObjectNode().put("resumedFrom",source.toString()));
            }
        }
        return new Outcome("SKIPPED","RECOVERY_UNAVAILABLE",null);
    }
}
