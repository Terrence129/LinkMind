package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

@Component
public final class WorkSearch implements LocalReadTool {
    private final WorkMapper works;
    private final ObjectMapper json;
    private final Definition definition;

    public WorkSearch(WorkMapper works, ObjectMapper json) {
        this.works = works;
        this.json = json;
        definition = new Definition("search_work",
                "Find delegated work by title or goal, including completed items. Use empty query to browse from offset 0.",
                json.readTree("""
                    {"type":"object","properties":{"query":{"type":"string"},"offset":{"type":"integer","minimum":0}},
                     "required":["query","offset"],"additionalProperties":false}
                    """), 1);
    }

    public Definition definition() { return definition; }

    public boolean available(Scope scope) { return "MAIN".equals(scope.entry()); }

    public Optional<JsonNode> read(Scope scope, JsonNode args) {
        boolean valid = args.isObject() && args.size() == 2 && args.path("query").isString()
                    && args.path("query").asString().length() <= 200 && args.path("query").asString().indexOf(0) < 0
                    && args.path("offset").isIntegralNumber() && args.path("offset").canConvertToInt()
                    && args.path("offset").asInt() >= 0;
        if (!valid) return Optional.empty();
        int offset = args.path("offset").asInt();
        var matches = works.discover(scope.conversationId(), scope.grantVersion(), false,
                args.path("query").asString(), 13, offset);
        var page = json.createObjectNode();
        page.set("items", json.valueToTree(matches.stream().limit(12).map(this::summary).toList()));
        if (matches.size() > 12) page.put("nextOffset", offset + 12L);
        return Optional.of(page);
    }

    JsonNode summary(WorkAccess.Item item) {
        var summary = json.createObjectNode().put("workId", item.id().toString()).put("version", item.version())
                .put("title", item.title()).put("status", item.state());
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
