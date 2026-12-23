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

import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/** External descriptions are untrusted. A readOnly hint is for presentation only, never a grant. */
@Component
public class ConnectorTransport {
    public record Tool(String name, String description, JsonNode inputSchema, boolean readOnly,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
                       Boolean destructive) {
        public Tool(String name,String description,JsonNode inputSchema,boolean readOnly) {
            this(name,description,inputSchema,readOnly,false);
        }
        public Tool {
            destructive=Boolean.TRUE.equals(destructive); // Legacy grants predate the destructive hint.
            if (name == null || !name.matches("[a-zA-Z0-9_.-]{1,128}") || description == null ||
                    description.length() > 16_384 || inputSchema == null || !inputSchema.isObject()
                    || !"object".equals(inputSchema.path("type").asString("")))
                throw new IllegalArgumentException("工具名称、描述或参数格式不受支持");
        }
    }

    public static final class InvalidArguments extends IllegalArgumentException {
        private final JsonNode issues;
        InvalidArguments(String message) { this(message,null); }
        InvalidArguments(String message,JsonNode issues) {
            super(message);
            this.issues=issues;
        }
        public JsonNode issues() { return issues; }
    }

    public static final class AuthRequired extends IllegalArgumentException {
        public AuthRequired() { super("服务拒绝访问，请在「设置 → 应用连接」核对账号和资源权限，必要时重新认证"); }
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
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(
            SpecificationVersion.DRAFT_2020_12, builder -> builder.schemaCacheEnabled(false)
                    .resourceLoaders(loaders -> loaders.add(iri -> {
                        throw new IllegalArgumentException("不允许外部引用");
                    })));

    private final StatelessDiscovery discovery=new StatelessDiscovery();
    private final ConnectorHttp http;
    // Only a protocol hint is shared by endpoint. Credentials, grants and session IDs never are.
    private final Map<String,String> legacy = Collections.synchronizedMap(new LinkedHashMap<>(16,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,String> entry) { return size()>128; }
    });

    public ConnectorTransport(ConnectorHttp http) {
        this.http = http;
    }

    private List<Tool> directory(McpSession mcp, String endpoint, Credential token, String version, boolean refresh) {
        String protocol = refresh ? null : legacy.get(endpoint);
        if (protocol == null) {
            try {
                var tools = version == null ? mcp.listTools() : discovery.load(endpoint,version,token,mcp);
                if (refresh) legacy.remove(endpoint);
                return tools;
            } catch (McpSession.HandshakeRequired fallback) {
                // Even callers sharing a failed directory probe must open their own legacy session.
                protocol = McpSession.VERSION;
            }
        }
        String negotiated = mcp.initialize(protocol);
        var tools = mcp.listTools();
        legacy.put(endpoint,negotiated);
        return tools;
    }

    public List<Tool> inspect(String spec) { return OpenApiOperations.parse(spec).tools(); }

    public List<Tool> discover(String endpoint, Credential token, String spec) {
        http.endpoint(endpoint);
        if (spec != null && !spec.isBlank()) return inspect(spec);
        try (var mcp = new McpSession(http, endpoint, token)) {
            return directory(mcp,endpoint,token,null,true);
        }
    }

    public JsonNode call(String endpoint, Credential token, String spec, String name, JsonNode arguments) {
        return dispatch(endpoint, token, spec, name, null, arguments, null, () -> {},null);
    }

    public JsonNode call(String endpoint, Credential token, String spec, Tool expected, JsonNode arguments) {
        return call(endpoint, token, spec, expected, arguments, () -> {});
    }

    /** The caller can recheck authorization and claim its operation after discovery but before dispatch. */
    public JsonNode call(String endpoint, Credential token, String spec, Tool expected,
                         JsonNode arguments, Runnable beforeSend) {
        return call(endpoint, token, spec, expected, arguments, null, beforeSend);
    }

    public JsonNode call(String endpoint, Credential token, String spec, Tool expected,
                         JsonNode arguments, String confirmedState, Runnable beforeSend) {
        return dispatch(endpoint, token, spec, expected.name(), expected, arguments, confirmedState, beforeSend,null);
    }

    public JsonNode callScoped(String endpoint,Credential token,String spec,Tool expected,JsonNode arguments,
                               String confirmedState,Runnable beforeSend,String connectionVersion) {
        return dispatch(endpoint,token,spec,expected.name(),expected,arguments,confirmedState,beforeSend,connectionVersion);
    }

    private JsonNode dispatch(String endpoint, Credential token, String spec, String name,
                              Tool expected, JsonNode arguments, String confirmedState, Runnable beforeSend,String version) {
        http.endpoint(endpoint);
        if (spec != null && !spec.isBlank()) {
            if (confirmedState != null || token!=null && token.apiKey()) throw new Changed();
            var api = OpenApiOperations.parse(spec);
            check(api.tools(), name, expected, arguments);
            return api.execute(http, endpoint, token, name, arguments, beforeSend);
        }
        try (var mcp = new McpSession(http, endpoint, token)) {
            var tools = confirmedState == null ? directory(mcp,endpoint,token,version,false) : mcp.listTools();
            check(tools, name, expected, arguments);
            return verified(token,mcp.call(name, arguments, confirmedState, beforeSend));
        }
    }

    /** Same negotiated MCP and live schema check, with a per-HTTP-exchange source budget. */
    public JsonNode readBound(String endpoint,Credential token,Tool expected,JsonNode arguments,ConnectorHttp.Guard guard) {
        http.endpoint(endpoint);
        if (expected.destructive() || token==null || !token.apiKey() || !endpoint.equals(token.endpoint())) throw new Changed();
        try (var mcp=new McpSession(http,endpoint,token,guard)) {
            var current=directory(mcp,endpoint,token,null,false);
            check(current,expected.name(),expected,arguments);
            return verified(token,mcp.call(expected.name(),arguments,null,()->{}));
        }
    }

    private void check(List<Tool> current, String name, Tool expected, JsonNode arguments) {
        Tool tool = current.stream().filter(item -> item.name().equals(name)).findFirst().orElseThrow(Changed::new);
        if (expected != null && !tool.equals(expected)) throw new Changed();
        validate(tool, arguments);
    }

    public static JsonNode localParameters(Tool tool) {
        return new LocalSchema(tool.inputSchema()).expand(tool.inputSchema());
    }

    public void validate(Tool tool, JsonNode arguments) {
        try {
            if (arguments != null && arguments.isObject() && arguments.toString().length() <= 131072
                    && tool.inputSchema().toString().length() <= 131072) {
                var schema = localParameters(tool);
                var errors=SCHEMAS.getSchema(schema).validate(arguments);
                if (errors.isEmpty()) return;
                // Report the failed schema constraint only. Validator prose and instance paths can contain private input.
                var issues=JSON.createArrayNode();
                for (var error:errors) {
                    var path=error.getEvaluationPath().toString();
                    var issue=issues.addObject().put("rule",error.getKeyword());
                    if (path.length()<=240) issue.put("schemaPath",path);
                    if ("required".equals(error.getKeyword()) && error.getProperty()!=null
                            && schema.path("properties").has(error.getProperty()) && error.getProperty().length()<=80)
                        issue.put("missing",error.getProperty());
                    if (issues.size()==4) break;
                }
                throw new InvalidArguments("参数不符合所选工具的定义",issues);
            }
        } catch (InvalidArguments mismatch) {
            throw mismatch;
        } catch (RuntimeException invalid) {
            throw new InvalidArguments("当前参数定义无法安全校验，请检查工具或更新连接");
        }
        throw new InvalidArguments("参数不符合所选工具的定义，请核对必填项、类型和取值范围");
    }

    private static JsonNode verified(Credential auth,JsonNode response) {
        if (auth==null || !auth.codeZero()) return response;
        var data=response.path("structuredContent");
        if (!data.has("code")) {
            String text=response.at("/content/0/text").asString("");
            if (!text.isEmpty()) data=parse(text,auth.value());
        }
        var code=data.path("code");
        if (!code.isIntegralNumber() || !code.canConvertToInt() || code.asInt()!=0 || !data.hasNonNull("data"))
            throw new ToolFailure(JSON.createObjectNode().set("structuredContent",data));
        return data;
    }

    /** A tool-level failure does not invalidate the entire OAuth connection. Never forward vendor prose. */
    public static final class ToolFailure extends IllegalArgumentException {
        ToolFailure(JsonNode result) {
            super(summary(result));
        }

        private static String summary(JsonNode result) {
            var error=result.path("structuredContent");
            var text=result.at("/content/0/text").asString("");
            if (!error.isObject() && text.length()<=16384 && text.stripLeading().startsWith("{")) {
                try { error=JSON.readTree(text); }
                catch (RuntimeException ignored) { /* Unstructured service errors stay private. */ }
            }
            var code=error.path("statusCode");
            if (!code.isIntegralNumber()) code=error.path("code");
            int status=code.isIntegralNumber() && code.canConvertToInt() ? code.asInt() : 0;
            if (status==401 || status==403)
                return "工具报告 "+status+"，请核对账号和该操作的 OAuth 授权范围";
            if (status>=400 && status<600) return "外部工具报告错误 "+status;
            return "外部工具报告执行失败，请核对参数和权限";
        }
    }

    public static final class Busy extends IllegalArgumentException {
        public final int seconds;
        Busy(String after) {
            super("外部服务暂时限流");
            seconds=after!=null && after.matches("[0-9]{1,6}") ? Math.max(1,Integer.parseInt(after)) : 2;
        }
    }

    static void success(ConnectorHttp.Response response) {
        if (response.status()==429) throw new Busy(response.headers().get("retry-after"));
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
