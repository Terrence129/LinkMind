package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

@Component
public record WorkSearch(WorkMapper works, ObjectMapper json) implements LocalReadTool {
    private static final Definition SEARCH = LocalReadTool.search("search_work",
            "Find delegated work by title or goal, including completed items. Use empty query to browse from offset 0.", false);

    public Definition definition() { return SEARCH; }

    public boolean available(Scope scope) {
        return scope.allowed() && (scope.webOwner() || "MAIN".equals(scope.entry()));
    }

    public boolean retainReceipt() { return false; }

    public Optional<JsonNode> read(Scope scope, JsonNode args) {
        if (!available(scope) || !LocalReadTool.validSearch(args) || args.path("query").asString().indexOf(0) >= 0
                || !works.accepts(scope.owner(),scope.turn().turnId())) return Optional.empty();
        int offset = args.path("offset").asInt();
        String query = args.path("query").asString();
        var matches = scope.ownerIngress()
                ? works.discoverChannel(scope.conversationId(),scope.grantVersion(),scope.turn().turnId(),query,13,offset)
                : works.discover(scope.conversationId(),scope.grantVersion(),false,query,13,offset);
        var page = json.createObjectNode();
        var items = page.putArray("items");
        matches.stream().limit(12).forEach(item -> items.add(summary(item)));
        if (matches.size() > 12) page.put("nextOffset", offset + 12L);
        return Optional.of(page);
    }

    JsonNode summary(WorkAccess.Item item) {
        var summary = json.createObjectNode().put("workId", item.id().toString()).put("version", item.version())
                .put("title", item.title()).put("status", item.state());
        item.schedule().ifPresent(schedule -> summary.set("schedule", json.valueToTree(schedule.view(item, null))));
        if (item.question() != null) {
            String question = item.question();
            summary.put("question", question.substring(0, question.offsetByCodePoints(0,
                    Math.min(180, question.codePointCount(0, question.length())))));
            if (question.length() > summary.path("question").asString().length()) summary.put("truncated", true);
        }
        if ("WORK_REPORT_MISSING".equals(item.reason())) summary.put("attention", item.reason());
        return summary;
    }

}
