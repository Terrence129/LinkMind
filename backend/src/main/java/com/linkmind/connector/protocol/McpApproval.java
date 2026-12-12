package com.linkmind.connector.protocol;

import tools.jackson.databind.JsonNode;

/** Stateless MCP form challenge. Only a single explicit, one-time decision is supported. */
public final class McpApproval extends RuntimeException {
    public record Form(String question, String message, String state) {
        @Override public String toString() { return "Form[redacted]"; }
    }
    private final Form form;
    private McpApproval(Form form) {
        super("服务要求本人确认本次操作");
        this.form = form;
    }
    public Form form() { return form; }

    static McpApproval parse(JsonNode result) {
        var requests = result.path("inputRequests");
        var request = requests.path("approval_choice");
        var params = request.path("params");
        var schema = params.path("requestedSchema");
        var choices = schema.at("/properties/approval_choice");
        var options = choices.path("enum");
        boolean once = false;
        if (options.isArray()) for (var option : options) {
            if ("ALLOW_ONCE".equals(option.asString(""))) once = true;
        }
        if (!once || requests.size()!=1 || !"elicitation/create".equals(request.path("method").asString(""))
                || !"form".equals(params.path("mode").asString(""))
                || !"object".equals(schema.path("type").asString("")) || schema.path("properties").size()!=1
                || schema.path("required").size()!=1 || !"approval_choice".equals(schema.at("/required/0").asString(""))
                || !"string".equals(choices.path("type").asString(""))
                || result.path("isError").asBoolean(false)
                || !valid(choices,"title",2048) || !valid(params,"message",32768)
                || !valid(result,"requestState",65536)) return new McpApproval(null);
        return new McpApproval(new Form(choices.path("title").asString(),params.path("message").asString(),
                result.path("requestState").asString()));
    }

    private static boolean valid(JsonNode node, String key, int limit) {
        var value=node.path(key);
        return value.isString() && !value.asString().isBlank() && value.asString().length()<=limit;
    }
}
