package com.linkmind.connector.protocol;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.linkmind.connector.protocol.ConnectorTransport.*;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorTransportTest {
    private static final String SPEC = """
            {"openapi":"3.1.0","servers":[{"url":"https://untrusted.example"}],
             "components":{"schemas":{"Ticket":{"type":"object","required":["title"],"properties":{
                 "title":{"type":"string","minLength":1}},"additionalProperties":false}}},
             "paths":{"/orders/{id}":{"get":{"operationId":"lookup","parameters":[
                  {"name":"id","in":"path","schema":{"type":"string"}},
                  {"name":"tag","in":"query","schema":{"type":"string"}}]}},
                 "/tickets":{"post":{"operationId":"publish","requestBody":{"required":true,
                     "content":{"application/json":{"schema":{"$ref":"#/components/schemas/Ticket"}}}}}}}}
            """;
    private HttpServer server;
    private String base;
    private ConnectorHttp http;
    private ConnectorTransport transport;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> observed = new AtomicReference<>();

    @Test void invalidArgumentsReportConstraintsWithoutEchoingPrivateInputs() {
        var tool=new Tool("get","Read",JSON.readTree("""
                {"type":"object","properties":{"mode":{"enum":["one","many"]},"range":{"type":"integer"}},
                 "required":["range"],"additionalProperties":false}
                """),true);
        var errors=assertThrows(InvalidArguments.class,()->transport.validate(tool,
                JSON.readTree("""
                {"mode":"hidden-value","hidden-key":32}
                """))).issues();
        assertTrue(errors.toString().contains("enum"));
        assertTrue(errors.toString().contains("range"));
        assertFalse(errors.toString().contains("hidden"));
        assertTrue(errors.size()<=4);
    }

    @BeforeEach
    void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
        http = new ConnectorHttp(base);
        transport = new ConnectorTransport(http);
    }

    @Test void headerKeyCannotLeaveTheConfirmedEndpoint() {
        var credential=new Credential(base+"/one","private-value",true,true);
        assertEquals("private-value",Credential.headers(base+"/one",credential).get("X-api-key"));
        assertFalse(Credential.headers(base+"/one",credential).containsKey("Authorization"));
        assertThrows(Changed.class,()->Credential.headers(base+"/other",credential));
        assertFalse(credential.toString().contains("private-value"));
    }

    @Test void discoveredSchemaAloneDeterminesRequiredInputs() {
        String endpoint=base+"/dynamic";
        var key=new Credential(endpoint,"private-value",true,false);
        String name="read_"+java.util.UUID.randomUUID();
        var schema=JSON.createObjectNode().put("type","object").put("additionalProperties",false);
        schema.putObject("properties").putObject("region").put("type","string");
        server.createContext("/dynamic", exchange -> {
            var request=JSON.readTree(exchange.getRequestBody().readAllBytes());
            var result=JSON.createObjectNode();
            if (request.path("method").asString().equals("tools/list")) {
                var tool=result.putArray("tools").addObject().put("name",name).put("title","Office");
                tool.set("inputSchema",schema);
            } else {
                calls.incrementAndGet();
                result.putObject("structuredContent").put("count",1);
            }
            reply(exchange,200,rpc(request.path("id").asInt(),result.toString()));
        });
        var first=transport.discover(endpoint,key,null).getFirst();
        assertEquals(name,first.name());
        assertEquals("Office",first.description());
        assertFalse(first.readOnly());
        var empty=JSON.createObjectNode();
        transport.call(endpoint,key,null,first,empty);
        schema.putArray("required").add("region");
        assertThrows(Changed.class,()->transport.call(endpoint,key,null,first,empty));
        var latest=transport.discover(endpoint,key,null).getFirst();
        assertThrows(InvalidArguments.class,()->transport.call(endpoint,key,null,latest,empty));
        transport.call(endpoint,key,null,latest,JSON.createObjectNode().put("region","east"));
        assertEquals(2,calls.get());
    }

    @Test void unsupportedFormNeverBecomesAOneTimeApproval() {
        String form = """
                {"requestState":"opaque","inputRequests":{"approval_choice":{"method":"elicitation/create",
                 "params":{"mode":"form","message":"Review this operation","requestedSchema":{
                  "type":"object","required":["approval_choice"],"properties":{
                  "approval_choice":{"type":"string","title":"Allow once?","enum":["ALLOW_ONCE","DENY_ONCE"]}}}}}}}
                """;
        assertEquals("opaque",McpApproval.parse(JSON.readTree(form)).form().state());
        for (var bad : List.of(form.replace("ALLOW_ONCE","ALLOW_TOOL_ALWAYS"),
                form.replace("form","url"),form.replace("opaque",""),form.replace("elicitation/create","other"))) {
            assertNull(McpApproval.parse(JSON.readTree(bad)).form());
        }
    }

    @AfterEach
    void tearDown() throws IOException {
        if (http != null) http.close();
        if (server != null) server.stop(0);
    }

    @Test
    void checksPublicAddressesAndOnlyAllowsReplayOnTheConfiguredPort() throws Exception {
        for (var url : List.of(base, "https://127.0.0.1", "http://public.example", "https://example.com/?token=abc",
                "https://a@b.com", "https://[::1]", "https://app.localhost", "file:///tmp/test")) {
            assertThrows(IllegalArgumentException.class, () -> ConnectorHttp.validate(url));
        }
        assertThrows(IllegalArgumentException.class, () -> http.endpoint(base.replace("127.0.0.1", "localhost")));
        assertThrows(IllegalArgumentException.class, () -> http.endpoint(base + "1"));
        assertThrows(IllegalArgumentException.class, () -> http.endpoint(base + "/a/../b"));
        for (var ip : List.of("0.0.0.0", "192.168.2.2", "100.77.0.1", "169.254.169.254", "10.1.1.1",
                "::1", "fd00::1", "fe80::1", "64:ff9b::1", "2001:db8::1", "::ffff:127.0.0.1"))
            assertFalse(ConnectorHttp.isPublic(InetAddress.getByName(ip)), ip);
        assertTrue(ConnectorHttp.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(ConnectorHttp.isPublic(InetAddress.getByName("2606:4700::1")));
    }

    @Test
    void noRedirectsNoCredentialsInErrorsAndBoundedReplies() {
        server.createContext("/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", base + "/sink");
            reply(exchange, 307, "");
        });
        server.createContext("/sink", exchange -> {
            calls.incrementAndGet();
            reply(exchange, 200, "{}");
        });
        server.createContext("/error", exchange -> reply(exchange, 403, "secret-101"));
        server.createContext("/large", exchange -> reply(exchange, 200, "x".repeat(ConnectorHttp.MAX_BYTES + 1)));
        server.createContext("/echo", exchange -> reply(exchange, 200, "{\"x\":\"secret-101\"}"));
        assertEquals(307, http.send("GET", base + "/redirect", Map.of(), null).status());
        assertEquals(0, calls.get());
        assertThrows(IllegalArgumentException.class, () -> http.send("GET", base + "/large", Map.of(), null));
        assertThrows(IllegalArgumentException.class,
                () -> http.send("GET", base + "/sink", Map.of("Host", "other.example"), null));
        assertThrows(IllegalArgumentException.class,
                () -> http.send("GET", base + "/sink", Map.of("Authorization", "v\r\nInjected: bad"), null));
        assertThrows(AuthRequired.class, () -> transport.discover(base + "/error", Credential.bearer("secret-101"), null));
        var error = assertThrows(IllegalArgumentException.class,
                () -> transport.discover(base + "/echo", Credential.bearer("secret-101"), null));
        assertFalse(error.getMessage().contains("secret-101"));
    }

    @Test
    void validatesLocallyThenCallsOnlyTheApprovedBaseWithEscapedInputs() {
        server.createContext("/api", exchange -> {
            calls.incrementAndGet();
            observed.set(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " " +
                    exchange.getRequestHeaders().getFirst("Authorization") + " " +
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, "{\"id\":9}");
        });
        var tools = transport.inspect(SPEC);
        assertEquals(2, tools.size());
        assertTrue(tools.getFirst().readOnly());
        assertFalse(tools.getLast().readOnly());
        assertEquals(0, calls.get());
        transport.call(base + "/api", Credential.bearer("secret-101"), SPEC, tools.getFirst(),
                JSON.readTree("{\"id\":\"A 1\",\"tag\":\"a&b=1\"}"));
        assertEquals("GET /api/orders/A%201?tag=a%26b%3D1 Bearer secret-101 ", observed.get());
        var body = JSON.readTree("{\"body\":{\"title\":\"排查\"}}");
        assertEquals(9, transport.call(base + "/api/", null, SPEC, "publish", body).path("id").asInt());
        assertEquals("POST /api/tickets null {\"title\":\"排查\"}", observed.get());
        for (String bad : List.of("{}", "{\"body\":{\"title\":null}}", "{\"body\":{\"title\":\"\"}}",
                "{\"body\":{\"title\":\"x\"},\"url\":\"y\"}")) {
            assertThrows(IllegalArgumentException.class,
                    () -> transport.call(base + "/api", null, SPEC, "publish", JSON.readTree(bad)));
        }
        for (String bad : List.of("../x", "%2f", ".", "a/b")) {
            assertThrows(IllegalArgumentException.class,
                    () -> transport.call(base + "/api", null, SPEC, "lookup", JSON.createObjectNode().put("id", bad)));
        }
        assertThrows(IllegalStateException.class, () -> transport.call(base + "/api", null, SPEC, tools.getLast(),
                body, () -> { throw new IllegalStateException("revoked"); }));
        assertEquals(2, calls.get());
    }

    @Test
    void rejectsExternalAndCyclicReferencesBeforeAccessingAnyone() {
        server.createContext("/schema", exchange -> {
            calls.incrementAndGet();
            reply(exchange, 200, "{}");
        });
        assertThrows(IllegalArgumentException.class, () ->
                transport.inspect(SPEC.replace("#/components/schemas/Ticket", base + "/schema")));
        assertThrows(IllegalArgumentException.class, () -> transport.inspect(SPEC.replace(
                "\"title\":{\"type\":\"string\",\"minLength\":1}", "\"title\":{\"$ref\":\"#/components/schemas/Ticket\"}")));
        assertThrows(IllegalArgumentException.class, () -> transport.inspect(SPEC.replace("/orders/", "//orders/")));
        assertThrows(IllegalArgumentException.class, () -> transport.inspect(SPEC.replace("publish", "lookup")));
        assertThrows(IllegalArgumentException.class, () -> transport.inspect(SPEC + "{}"));
        var malicious = new Tool("get", "", JSON.readTree("{\"type\":\"object\",\"$ref\":\"" + base + "/schema\"}"), true);
        assertThrows(IllegalArgumentException.class, () -> transport.validate(malicious, JSON.createObjectNode()));
        assertEquals(0, calls.get());
    }

    @Test
    void mcpNegotiatesSessionPaginatesAndMatchesOnlyTheRightEvent() {
        server.createContext("/mcp", this::mcp);
        var tools = transport.discover(base + "/mcp", Credential.bearer("secret-101"), null);
        assertEquals(List.of("find", "create"), tools.stream().map(Tool::name).toList());
        assertTrue(tools.getFirst().readOnly());
        assertFalse(tools.getLast().readOnly());
        var args = JSON.readTree("{\"key\":1}");
        var result = transport.call(base + "/mcp", Credential.bearer("secret-101"), null, tools.getFirst(), args);
        assertEquals("ok", result.at("/content/0/text").asString());
        assertFalse(result.has("_meta"));
        assertEquals("find:1", observed.get());
        var changed = new Tool("find", "different", tools.getFirst().inputSchema(), true);
        assertThrows(Changed.class, () -> transport.call(base + "/mcp", Credential.bearer("secret-101"), null, changed, args));
        assertThrows(IllegalArgumentException.class,
                () -> transport.call(base + "/mcp", Credential.bearer("secret-101"), null, tools.getFirst(), JSON.createObjectNode()));
        assertThrows(IllegalStateException.class, () -> transport.call(base + "/mcp", Credential.bearer("secret-101"), null,
                tools.getFirst(), args, () -> { throw new IllegalStateException("too late"); }));
        assertEquals(1, calls.get());
    }

    @Test
    void modernErrorsAndAccessFailuresNeverStartHandshake() {
        var status = new AtomicInteger(400);
        var body = new AtomicReference<>("");
        server.createContext("/reject", exchange -> {
            calls.incrementAndGet();
            reply(exchange,status.get(),body.get());
        });
        for (int code : List.of(-32020,-32021,-32022)) {
            body.set("{\"jsonrpc\":\"2.0\",\"error\":{\"code\":" + code + ",\"message\":\"modern\"}}");
            assertThrows(IllegalArgumentException.class, () -> transport.discover(base+"/reject",null,null));
        }
        body.set("");
        for (int rejection : List.of(401,403,404,429,500)) {
            status.set(rejection);
            assertThrows(IllegalArgumentException.class, () -> transport.discover(base+"/reject",null,null));
        }
        assertEquals(8,calls.get());
    }

    @Test
    void neverDowngradesOnSecondPageOrReplaysARejectedCall() {
        var methods = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var page = new AtomicReference<>("{\"tools\":[],\"nextCursor\":\"more\"}");
        server.createContext("/modern", exchange -> {
            var request = JSON.readTree(exchange.getRequestBody());
            var method = request.path("method").asString();
            methods.add(method);
            if (method.equals("tools/list") && !request.path("params").has("cursor"))
                reply(exchange,200,rpc(request.path("id").asInt(),page.get()));
            else reply(exchange,400,"");
        });
        String endpoint = base+"/modern";
        assertThrows(IllegalArgumentException.class, () -> transport.discover(endpoint,null,null));
        assertEquals(List.of("tools/list","tools/list"),methods);
        methods.clear();
        page.set("""
                {"tools":[{"name":"write","inputSchema":{"type":"object"}}]}
                """);
        assertThrows(IllegalArgumentException.class, () ->
                transport.call(endpoint,null,null,"write",JSON.createObjectNode()));
        assertEquals(List.of("tools/list","tools/call"),methods);
    }

    @Test
    void manualRefreshDetectsUpgradeAndDropsLegacyHint() {
        var methods = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var upgraded = new java.util.concurrent.atomic.AtomicBoolean();
        server.createContext("/upgrade", exchange -> {
            var method = exchange.getRequestHeaders().getFirst("Mcp-Method");
            methods.add(method == null ? "legacy" : method);
            if (!upgraded.get()) { mcp(exchange); return; }
            var request = JSON.readTree(exchange.getRequestBody());
            reply(exchange,200,rpc(request.path("id").asInt(),"""
                    {"tools":[{"name":"find","inputSchema":{"type":"object"}}]}
                    """));
        });
        String endpoint = base+"/upgrade";
        transport.discover(endpoint,Credential.bearer("secret-101"),null);
        assertEquals(List.of("tools/list","legacy","legacy","legacy","legacy","legacy"),methods);
        methods.clear();
        upgraded.set(true);
        var tool = transport.discover(endpoint,Credential.bearer("secret-101"),null).getFirst();
        assertThrows(IllegalStateException.class, () -> transport.call(endpoint,Credential.bearer("secret-101"),null,tool,
                JSON.createObjectNode(), () -> { throw new IllegalStateException("revoked"); }));
        assertEquals(List.of("tools/list","tools/list"),methods);
    }

    @Test
    void scopedStatelessCacheRespectsZeroTtlCredentialsVersionAndFreshReview() {
        var lists=new AtomicInteger();
        var ttl=new AtomicInteger(10000);
        String endpoint=base+"/stateless";
        server.createContext("/stateless", exchange -> {
            var req=JSON.readTree(exchange.getRequestBody().readAllBytes());
            var result=JSON.createObjectNode().put("ttlMs",ttl.get()).put("cacheScope","private");
            switch (req.path("method").asString()) {
                case "tools/list" -> {
                    lists.incrementAndGet();
                    var tool=result.putArray("tools").addObject().put("name","read");
                    tool.putObject("inputSchema").put("type","object");
                    tool.putObject("annotations").put("readOnlyHint",true);
                }
                case "tools/call" -> {
                    calls.incrementAndGet();
                    result.putArray("content").addObject().put("type","text").put("text","ok");
                }
                default -> throw new AssertionError();
            }
            reply(exchange,200,rpc(req.path("id").asInt(),result.toString()));
        });
        var expected=new Tool("read","",JSON.createObjectNode().put("type","object"),true);
        java.util.function.BiConsumer<String,String> read=(token,revision)->transport.callScoped(
                endpoint,Credential.bearer(token),null,expected,JSON.createObjectNode(),null,()->{},revision);
        read.accept("secret-A","A:1");
        read.accept("secret-A","A:1");
        assertEquals(1,lists.get());
        read.accept("secret-A","B:1");
        read.accept("secret-B","B:1");
        assertEquals(3,lists.get());
        ttl.set(0);
        read.accept("secret-A","A:2");
        read.accept("secret-A","A:2");
        transport.call(endpoint,Credential.bearer("secret-A"),null,expected,JSON.createObjectNode());
        assertEquals(6,lists.get());
        assertEquals(7,calls.get());
    }

    @Test
    void refusesUnexpectedIdsAndNeverReplaysAnInterruptedPost() {
        server.createContext("/wrong", exchange -> reply(exchange, 200, rpc(99, "{}")));
        server.createContext("/abort", exchange -> {
            calls.incrementAndGet();
            exchange.close();
        });
        assertThrows(IllegalArgumentException.class, () -> transport.discover(base + "/wrong", null, null));
        assertThrows(IllegalArgumentException.class, () -> http.send("POST", base + "/abort", Map.of(), "{}"));
        assertEquals(1, calls.get());
    }

    @Test
    void localPointersResolveAndSchemaKeywordsCanBeParameterNames() {
        var tool = new Tool("search", "", JSON.readTree("""
                {"type":"object", "$defs":{"text":{"type":"string","minLength":1}},
                 "properties":{"pattern":{"$ref":"#/$defs/text"},"definitions":{"type":"integer"}},
                 "required":["pattern","definitions"],"additionalProperties":false}
                """), true);
        transport.validate(tool, JSON.readTree("{\"pattern\":\"ok\",\"definitions\":3}"));
        assertThrows(IllegalArgumentException.class,
                () -> transport.validate(tool, JSON.readTree("{\"pattern\":\"\",\"definitions\":3}")));
    }

    @Test
    void malformedSchemasNeverReachAHandler() {
        var schema = "{\"type\":\"object\",\"properties\":{\"value\":%s}}";
        for (String fragment : List.of("{\"$dynamicRef\":\"#\"}", "{\"$ref\":\"#/properties/value\"}",
                "{\"type\":\"string\",\"pattern\":\"(a+)+\"}")) {
            var tool = new Tool("inspect", "", JSON.readTree(schema.formatted(fragment)), true);
            assertThrows(IllegalArgumentException.class,
                    () -> transport.validate(tool, JSON.createObjectNode().put("value", "hello")));
        }
    }

    @Test void chunkedStreamKeepsOnlyCompleteMatchingReplies() {
        server.createContext("/events",this::mcp);
        var args=JSON.createObjectNode().put("key",2);
        var failure=assertThrows(ToolFailure.class,()->transport.call(base+"/events",Credential.bearer("secret-101"),null,"find",args));
        assertTrue(failure.getMessage().contains("401"));
        assertFalse(failure.getMessage().contains("private"));
        args.put("key",3);
        assertThrows(ConnectorHttp.InterruptedRequest.class,()->transport.call(base+"/events",Credential.bearer("secret-101"),null,"find",args));
        assertEquals(2,calls.get());
    }

    private void mcp(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        if (!"Bearer secret-101".equals(headers.getFirst("Authorization"))) { reply(exchange, 403, ""); return; }
        if ("DELETE".equals(exchange.getRequestMethod())) { reply(exchange, 200, ""); return; }
        JsonNode request = JSON.readTree(exchange.getRequestBody());
        String method = request.path("method").asString();
        int id = request.path("id").asInt(-1);
        if (method.equals("initialize")) {
            exchange.getResponseHeaders().set("Mcp-Session-Id", "session-Z");
            reply(exchange, 200, rpc(id, "{\"protocolVersion\":\"2025-06-18\"}"));
            return;
        }
        if (!"session-Z".equals(headers.getFirst("Mcp-Session-Id")) ||
                !"2025-06-18".equals(headers.getFirst("MCP-Protocol-Version"))) {
            reply(exchange, 400, ""); return;
        }
        switch (method) {
            case "notifications/initialized" -> reply(exchange, 202, "");
            case "tools/list" -> {
                if (request.at("/params/cursor").isMissingNode()) {
                    reply(exchange, 200, rpc(id, """
                            {"tools":[{"name":"find","annotations":{"readOnlyHint":true},
                            "inputSchema":{"type":"object","properties":{"key":{"type":"integer"}},"required":["key"]}}],
                            "nextCursor":"C2"}
                            """));
                } else {
                    reply(exchange, 200, rpc(id, "{\"tools\":[{\"name\":\"create\",\"inputSchema\":{\"type\":\"object\"}}]}"));
                }
            }
            case "tools/call" -> {
                calls.incrementAndGet();
                observed.set(request.at("/params/name").asString() + ":" + request.at("/params/arguments/key").asInt());
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                if (exchange.getRequestURI().getPath().equals("/events")) {
                    try (exchange) {
                        exchange.sendResponseHeaders(200,0);
                        var result=JSON.createObjectNode().put("isError",true);
                        result.putArray("content").addObject().put("type","text")
                                .put("text",JSON.createObjectNode().put("statusCode",401).put("message","private").toString());
                        boolean complete=request.at("/params/arguments/key").asInt()==2;
                        String event="data: "+rpc(id,result.toString())+(complete?"\n\n":"");
                        exchange.getResponseBody().write(event.getBytes(StandardCharsets.UTF_8));
                        exchange.getResponseBody().flush();
                    }
                    return;
                }
                reply(exchange, 200, ":ping\r\nevent: message\r\ndata: " + rpc(id + 1, "{}") + "\r\n\r\n"
                        + "data: " + rpc(id, "{\"_meta\":{\"omit\":true},\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}") + "\n\n");
            }
            default -> reply(exchange, 400, "");
        }
    }

    private static String rpc(int id, String result) {
        return "{\"id\":" + id + ",\"jsonrpc\":\"2.0\",\"result\":" + result + "}";
    }

    private static void reply(HttpExchange exchange, int status, String text) throws IOException {
        try (exchange) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
