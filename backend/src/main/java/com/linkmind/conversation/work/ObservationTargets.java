package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** Only the requesting, currently permitted model sees this page. No persisted target list for future turns. */
@Component
record ObservationTargets(OriginMapper origins, WorkMapper works, WorkObservations observations,
                          ObjectMapper json) implements LocalReadTool {
    private static final Definition SEARCH = LocalReadTool.search("read_observation_targets",
            "Find licensed local sources for a private follow-up. Match a literal field or name, or browse "
                    + "with empty query. Listing does not subscribe. Use targetRef in accept_work.",true);

    @Override public Definition definition() { return SEARCH; }

    @Override public boolean retainReceipt() { return false; }

    @Override public boolean available(Scope scope) {
        return scope.allowed() && scope.webOwner() && works.accepts(scope.owner(),scope.turn().turnId());
    }

    @Override public Outcome execute(Scope scope, Turn turn, int step, UUID operation, JsonNode args) {
        if (!available(scope) || origins.web(scope.owner(),scope.conversationId(),turn.turnId(),operation)
                .filter(origin -> origin.originGrantVersion()==scope.grantVersion()).isEmpty())
            return new Outcome("SKIPPED","WORK_ORIGIN_REQUIRED",null);
        return LocalReadTool.super.execute(scope,turn,step,operation,args);
    }

    @Override public Optional<JsonNode> read(Scope scope, JsonNode args) {
        if (!available(scope) || !args.isObject() || !LocalReadTool.validSearch(args)) return Optional.empty();
        int offset = args.path("offset").asInt();
        var query = args.path("query").asString().toLowerCase(Locale.ROOT);
        var model = scope.choice().provider()+"/"+scope.choice().model();
        var targets = observations.targets(scope.owner(),scope.conversationId(),model).stream()
                .filter(t -> t.label().toLowerCase(Locale.ROOT).contains(query)).skip(offset).limit(13).toList();
        var page = json.createObjectNode();
        page.set("targets",json.valueToTree(targets.stream().limit(12).toList()));
        if (targets.size()>12) page.put("nextOffset",offset+12);
        return Optional.of(page);
    }
}
