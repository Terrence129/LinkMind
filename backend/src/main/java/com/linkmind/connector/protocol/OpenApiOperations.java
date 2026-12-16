package com.linkmind.connector.protocol;

import tools.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import static com.linkmind.connector.protocol.ConnectorTransport.*;

/** A constrained, declarative OpenAPI 3 adapter. Only the account's confirmed base URL is used. */
final class OpenApiOperations {
    private static final Set<String> METHODS = Set.of("get", "post", "put", "patch", "delete");
    private static final Pattern SLOT = Pattern.compile("\\{([a-zA-Z0-9_.-]+)}");

    private record Operation(Tool tool, String method, String path, List<String> pathKeys, List<String> queryKeys) {}
    private final Map<String, Operation> operations = new LinkedHashMap<>();

    static OpenApiOperations parse(String spec) {
        if (spec == null || spec.length() > 512 * 1024)
            throw new IllegalArgumentException("请提供不超过 512K 字符的 OpenAPI JSON 文档");
        var document = ConnectorTransport.parse(spec, null);
        String version = document.path("openapi").asString("");
        if (!(version.startsWith("3.0.") || version.startsWith("3.1.")) || !document.path("paths").isObject())
            throw new IllegalArgumentException("需要含 paths 的 OpenAPI 3.0 或 3.1 JSON");
        var api = new OpenApiOperations();
        var schemas = new LocalSchema(document);
        for (var path : document.path("paths").properties()) {
            String route = path.getKey();
            if (!route.startsWith("/") || route.contains("//") || route.contains("..") ||
                    !SLOT.matcher(route).replaceAll("p").matches("[a-zA-Z0-9_./~-]+"))
                throw new IllegalArgumentException("接口路径只可包含普通路径段与命名参数");
            for (var entry : path.getValue().properties()) {
                String method = entry.getKey();
                if (!METHODS.contains(method)) continue;
                var op = api.operation(schemas, method, route, path.getValue(), entry.getValue());
                if (api.operations.put(op.tool().name(), op) != null || api.operations.size() > 256)
                    throw new IllegalArgumentException("operationId 重复或数量超出限制");
            }
        }
        if (api.operations.isEmpty()) throw new IllegalArgumentException("文档中没有受支持的操作");
        return api;
    }

    private Operation operation(LocalSchema schemas, String method, String route, JsonNode path, JsonNode operation) {
        var properties = JSON.createObjectNode();
        var required = JSON.createArrayNode();
        var pathKeys = new ArrayList<String>();
        var queryKeys = new ArrayList<String>();
        String name = operation.path("operationId").asString("");
        if (name.isBlank() || !operation.isObject()) throw new IllegalArgumentException("每个接口都需要 operationId");

        for (JsonNode holder : List.of(path, operation)) {
            JsonNode params = holder.path("parameters");
            if (params.isMissingNode()) continue;
            if (!params.isArray()) throw new IllegalArgumentException("parameters 必须是列表");
            for (JsonNode item : params) {
                var parameter = schemas.expand(item);
                String key = parameter.path("name").asString("");
                String in = parameter.path("in").asString("");
                var schema = parameter.path("schema");
                if (!key.matches("[a-zA-Z0-9_.-]{1,128}") || key.equals("body") || properties.has(key)
                        || !Set.of("string", "integer", "number", "boolean").contains(schema.path("type").asString("")))
                    throw new IllegalArgumentException("参数需使用不重复的标量名称，body 为请求体保留");
                switch (in) {
                    case "path" -> pathKeys.add(key);
                    case "query" -> queryKeys.add(key);
                    default -> throw new IllegalArgumentException("仅支持路径和查询参数，认证在连接中管理");
                }
                properties.set(key, schema);
                if ("path".equals(in) || parameter.path("required").asBoolean(false)) required.add(key);
            }
        }
        var slots = new HashSet<String>();
        SLOT.matcher(route).results().forEach(match -> slots.add(match.group(1)));
        if (!slots.equals(new HashSet<>(pathKeys))) throw new IllegalArgumentException("路径参数与模板不一致");
        if (operation.has("requestBody")) {
            var body = schemas.expand(operation.path("requestBody"));
            var schema = body.path("content").path("application/json").path("schema");
            if (method.equals("get") || !schema.isObject()) throw new IllegalArgumentException("仅支持非 GET 的 JSON 请求体");
            properties.set("body", schema);
            if (body.path("required").asBoolean(false)) required.add("body");
        }
        var input = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        input.set("properties", properties);
        input.set("required", required);
        String verb = method.toUpperCase(java.util.Locale.ROOT);
        String description = verb + " " + route + " " +
                operation.path("summary").asString(operation.path("description").asString(""));
        return new Operation(new Tool(name, description.strip(), input, method.equals("get"), method.equals("delete")),
                verb, route, pathKeys, queryKeys);
    }

    List<Tool> tools() { return operations.values().stream().map(Operation::tool).toList(); }

    JsonNode execute(ConnectorHttp http, String base, Credential token, String name, JsonNode args, Runnable beforeSend) {
        var op = operations.get(name);
        String path = op.path();
        for (String key : op.pathKeys()) {
            String value = args.path(key).asString("");
            if (value.isBlank() || value.equals(".") || value.equals("..") || value.contains("/") ||
                    value.contains("\\") || value.contains("%") || value.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("路径参数必须是单个有效的路径段");
            path = path.replace("{" + key + "}", encode(value));
        }
        var query = new StringJoiner("&", "?", "").setEmptyValue("");
        for (String key : op.queryKeys()) {
            if (args.has(key)) query.add(encode(key) + "=" + encode(args.path(key).asString("")));
        }
        String url = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + path + query;
        var headers = Credential.headers(base,token);
        String body = null;
        if (args.has("body")) {
            headers.put("Content-Type", "application/json");
            body = JSON.writeValueAsString(args.path("body"));
        }
        beforeSend.run();
        var response = http.send(op.method(), url, headers, body);
        success(response);
        if (response.body().isBlank()) return JSON.createObjectNode().put("httpStatus", response.status());
        return ConnectorTransport.parse(response.body(), token==null?null:token.value());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
