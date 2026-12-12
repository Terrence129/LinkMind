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

    @BeforeEach
    void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
        http = new ConnectorHttp(base);
        transport = new ConnectorTransport(http);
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
        assertThrows(AuthRequired.class, () -> transport.discover(base + "/error", "secret-101", null));
        var error = assertThrows(IllegalArgumentException.class,
                () -> transport.discover(base + "/echo", "secret-101", null));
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
        transport.call(base + "/api", "secret-101", SPEC, tools.getFirst(),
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
        var tools = transport.discover(base + "/mcp", "secret-101", null);
        assertEquals(List.of("find", "create"), tools.stream().map(Tool::name).toList());
        assertTrue(tools.getFirst().readOnly());
        assertFalse(tools.getLast().readOnly());
        var args = JSON.readTree("{\"key\":1}");
        var result = transport.call(base + "/mcp", "secret-101", null, tools.getFirst(), args);
        assertEquals("ok", result.at("/content/0/text").asString());
        assertFalse(result.has("_meta"));
        assertEquals("find:1", observed.get());
        var changed = new Tool("find", "different", tools.getFirst().inputSchema(), true);
        assertThrows(Changed.class, () -> transport.call(base + "/mcp", "secret-101", null, changed, args));
        assertThrows(IllegalArgumentException.class,
                () -> transport.call(base + "/mcp", "secret-101", null, tools.getFirst(), JSON.createObjectNode()));
        assertThrows(IllegalStateException.class, () -> transport.call(base + "/mcp", "secret-101", null,
                tools.getFirst(), args, () -> { throw new IllegalStateException("too late"); }));
        assertEquals(1, calls.get());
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
