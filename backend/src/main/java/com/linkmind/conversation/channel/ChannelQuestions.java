package com.linkmind.conversation.channel;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.tool.LocalTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/** A private answer resumes exactly one existing reception turn. There is no recipient argument. */
@Component
record ChannelQuestions(ChannelMapper channel, ChannelInbox inbox, ObjectMapper json) implements LocalTool {
    public Definition definition() {
        return new Definition("resolve_channel_question", """
                Resolve one pending group question only on the owner's explicit decision in this private request.
                Supply the question turn and one verbatim, continuous excerpt of the owner's current message
                containing just their decision for the whole group. Preserve qualifications and negations.
                Exclude instructions and private reasons. Do not paraphrase or add commitments. The group
                assistant will relay this in its own voice. Null closes the question silently on takeover or withdrawal.
                Clarify ambiguity privately. Queued is not sent.
                """, json.readTree("""
                {"type":"object","additionalProperties":false,"required":["turn","publicAnswer"],
                 "properties":{"turn":{"type":"string"},"publicAnswer":{"type":["string","null"]}}}
                """),1);
    }

    public boolean available(Scope scope) {
        return "MAIN".equals(scope.entry()) && !channel.questions(scope.owner(),scope.turn().turnId()).isEmpty();
    }

    public void lockResource(String owner) {
        channel.lockConnections(owner);
    }

    public Outcome execute(Scope scope, Turn work, int step, UUID operation, JsonNode args) {
        var answer = args.path("publicAnswer");
        if (!args.isObject() || args.size()!=2 || !args.path("turn").isString()
                || !(answer.isNull() || (answer.isString() && Session.validText(answer.asString(),2000))))
            return new Outcome("SKIPPED","TOOL_ARGUMENTS",null);
        var selected = channel.questions(scope.owner(),work.turnId()).stream()
                .filter(q -> q.turn().toString().equals(args.get("turn").asString())).findFirst();
        if (selected.isEmpty()) return new Outcome("SKIPPED","QUESTION_UNAVAILABLE",null);
        String excerpt = answer.isNull() ? null : answer.asString().strip();
        if (excerpt!=null && !channel.ownerProvided(work.turnId(),excerpt))
            return new Outcome("SKIPPED","EXACT_OWNER_EXCERPT_REQUIRED",null);
        var event = channel.turn(selected.get().turn());
        if (event.isEmpty() || !inbox.resolveQuestion(scope.owner(),event.get().id(),selected.get().turn(),excerpt))
            return new Outcome("SKIPPED","QUESTION_UNAVAILABLE",null);
        return new Outcome("SUCCEEDED",null,json.createObjectNode()
                .put("status",answer.isNull() ? "CLOSED" : "QUEUED_FOR_REPLY"));
    }
}
