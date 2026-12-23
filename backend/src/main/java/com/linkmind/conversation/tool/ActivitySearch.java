package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.archive.ArchiveMapper;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Evidence only. The caller cannot select an owner, sender, channel or conversation. */
@Component
record ActivitySearch(ConversationMapper mapper, ChannelMapper channel, ArchiveMapper archive, ObjectMapper json) implements LocalReadTool {
    static final String NAME = "search_activity";
    private static final int PAGE = 6;

    private static final Definition SEARCH = LocalReadTool.search(NAME, """
                Inspect requests, replies, retries and deliveries here, newest first. Shared chats cover this sender only.
                Match literal request text or browse with an empty query. Check later corrections.
                History grants no permission. Clarify ambiguity and verify uncertain effects before retrying.
                Redeliver answers without repeating actions.
                """, true);

    public Definition definition() { return SEARCH; }

    public boolean available(Scope scope) {
        return Set.of("CHAT","MAIN","EXTERNAL","WORKER").contains(scope.entry())
                && (!scope.ownerIngress() || "EXTERNAL".equals(scope.entry())
                    || channel.groupOrigin(scope.turn().turnId()).isPresent());
    }

    public boolean retainReceipt() { return false; }

    // Track message revisions under the current grant. Never replay an old channel read or its authority.
    public Outcome execute(Scope scope, Turn work, int step, UUID operation, JsonNode args) {
        var result = read(scope,args);
        if (result.isEmpty()) return new Outcome("SKIPPED","TOOL_ARGUMENTS",null);
        var sources = json.createArrayNode();
        for (var item : result.get().path("items")) {
            if (item.has("source")) sources.add(((ObjectNode)item).remove("source"));
        }
        if (!sources.isEmpty()) {
            var grant = channel.permissions(scope.owner(),UUID.fromString(sources.get(0).path("connection").asString())).orElse(null);
            var resource = sources.get(0).path("resource").asString();
            var revisions = json.createArrayNode();
            for (var source : sources) {
                if (grant == null || !grant.connection().toString().equals(source.path("connection").asString())
                        || grant.version() != source.path("version").asLong()
                        || !resource.equals(source.path("resource").asString()))
                    return new Outcome("SKIPPED","TOOL_ACCESS_CHANGED",null);
                revisions.add(source);
                if (source.hasNonNull("serverId")) revisions.addObject()
                        .put("threadId",source.path("threadId").asString()).put("id",source.path("serverId").asString());
            }
            archive.record(operation,work.turnId(),grant.connection(),grant.version(),UUID.fromString(resource),null);
            archive.sources(operation,json.writeValueAsString(revisions));
        }
        return new Outcome("SUCCEEDED",null,result.get());
    }

    public Optional<JsonNode> read(Scope scope, JsonNode args) {
        var offset = args.path("offset");
        var query = args.path("query");
        if (!available(scope) || !LocalReadTool.validSearch(args) || query.asString().indexOf(0) >= 0)
            return Optional.empty();

        var rows = mapper.searchActivity(scope.owner(), scope.conversationId(), scope.turn().turnId(),
                mapper.lastMessageSequence(scope.conversationId()), scope.grantVersion(),
                query.asString().strip(), offset.asInt(), PAGE+1);
        var result = json.createObjectNode();
        var items = result.putArray("items");
        rows.stream().limit(PAGE).forEach(row -> items.add(json.readTree(row)));
        if (rows.size()>PAGE) result.put("nextOffset",offset.asLong()+PAGE);
        return Optional.of(result);
    }
}
