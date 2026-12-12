package com.linkmind.connector.protocol;

import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** External descriptions are untrusted. A readOnly hint is for presentation only, never a grant. */
@Component
public class ConnectorTransport {
    public record Tool(String name, String description, JsonNode inputSchema, boolean readOnly) {
        public Tool {
            if (name == null || !name.matches("[a-zA-Z0-9_.-]{1,128}") || description == null ||
                    description.length() > 16_384 || inputSchema == null || !inputSchema.isObject()
                    || !"object".equals(inputSchema.path("type").asString("")))
                throw new IllegalArgumentException("工具名称、描述或参数格式不受支持");
        }
    }

    public static final class AuthRequired extends IllegalArgumentException {
        public AuthRequired() { super("服务拒绝访问，请核对账号、认证和资源权限"); }
    }

    public static final class NotFound extends IllegalArgumentException {
        public NotFound() { super("服务返回 HTTP 404"); }
    }

    public static final class Changed extends IllegalArgumentException {
        public Changed() { super("工具已移除或定义已变化，请刷新连接并核对权限"); }
    }

    public static JsonNode parseArguments(String arguments) {
        return JSON.readTree(arguments);
    }

    static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(48).build()).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12, builder -> builder.schemaCacheEnabled(false)
                    .resourceLoaders(loaders -> loaders.add(iri -> {
                        throw new IllegalArgumentException("不允许外部引用");
                    })));

    private final ConnectorHttp http;

    public ConnectorTransport(ConnectorHttp http) { this.http = http; }

    public List<Tool> inspect(String spec) { return OpenApiOperations.parse(spec).tools(); }

    public List<Tool> discover(String endpoint, String token, String spec) {
        http.endpoint(endpoint);
        if (spec != null && !spec.isBlank()) return inspect(spec);
        try (var mcp = new McpSession(http, endpoint, token)) { return mcp.listTools(); }
    }

    public JsonNode call(String endpoint, String token, String spec, String name, JsonNode arguments) {
        return dispatch(endpoint, token, spec, name, null, arguments, () -> {});
    }

    public JsonNode call(String endpoint, String token, String spec, Tool expected, JsonNode arguments) {
        return call(endpoint, token, spec, expected, arguments, () -> {});
    }

    /** The caller can recheck authorization and claim its operation after discovery but before dispatch. */
    public JsonNode call(String endpoint, String token, String spec, Tool expected,
                         JsonNode arguments, Runnable beforeSend) {
        return dispatch(endpoint, token, spec, expected.name(), expected, arguments, beforeSend);
    }

    private JsonNode dispatch(String endpoint, String token, String spec, String name,
                              Tool expected, JsonNode arguments, Runnable beforeSend) {
        http.endpoint(endpoint);
        if (spec != null && !spec.isBlank()) {
            var api = OpenApiOperations.parse(spec);
            check(api.tools(), name, expected, arguments);
            return api.execute(http, endpoint, token, name, arguments, beforeSend);
        }
        try (var mcp = new McpSession(http, endpoint, token)) {
            check(mcp.listTools(), name, expected, arguments);
            return mcp.call(name, arguments, beforeSend);
        }
    }

    private void check(List<Tool> current, String name, Tool expected, JsonNode arguments) {
        Tool tool = current.stream().filter(item -> item.name().equals(name)).findFirst().orElseThrow(Changed::new);
        if (expected != null && !tool.equals(expected)) throw new Changed();
        validate(tool, arguments);
    }

    public void validate(Tool tool, JsonNode arguments) {
        try {
            if (arguments != null && arguments.isObject() && arguments.toString().length() <= 131072
                    && tool.inputSchema().toString().length() <= 131072) {
                var schema = new LocalSchema(tool.inputSchema()).expand(tool.inputSchema());
                if (SCHEMAS.getSchema(schema).validate(arguments).isEmpty()) return;
            }
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("当前参数定义无法安全校验，请检查工具或更新连接");
        }
        throw new IllegalArgumentException("参数不符合所选工具的定义，请核对必填项、类型和取值范围");
    }

    static Map<String, String> headers(String token) {
        var headers = new HashMap<String, String>();
        headers.put("Accept", "application/json");
        if (token != null && !token.isBlank()) headers.put("Authorization", "Bearer " + token);
        return headers;
    }

    static void success(ConnectorHttp.Response response) {
        if (response.status() == 401 || response.status() == 403) throw new AuthRequired();
        if (response.status() == 404) throw new NotFound();
        if (response.status() < 200 || response.status() >= 300)
            throw new IllegalArgumentException("外部服务返回 HTTP " + response.status() + "，请核对原操作");
    }

    private static boolean reflects(JsonNode node, String token) {
        if (node.isString()) return node.asString().contains(token);
        if (node.isObject()) {
            for (var field : node.properties())
                if (field.getKey().contains(token) || reflects(field.getValue(), token)) return true;
        } else if (node.isArray()) {
            for (JsonNode child : node) if (reflects(child, token)) return true;
        }
        return false;
    }

    static JsonNode parse(String text, String token) {
        try {
            JsonNode value = JSON.readTree(text);
            if (value == null || value.isMissingNode() || token != null && !token.isBlank()
                    && reflects(value, token)) throw new IllegalArgumentException();
            return value;
        } catch (RuntimeException invalid) {
            // A malformed response or a reflected secret must not reach logs or a model.
            throw new IllegalArgumentException("服务数据格式无效或包含凭据，无法交给助手");
        }
    }
}
