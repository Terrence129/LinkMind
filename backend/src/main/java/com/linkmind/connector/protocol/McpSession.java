package com.linkmind.connector.protocol;

import tools.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.linkmind.connector.protocol.ConnectorTransport.*;

/** One stateless invocation owns a fresh Streamable HTTP session. No auth or session crosses accounts. */
final class McpSession implements AutoCloseable {
    private static final String VERSION = "2025-11-25";
    private static final Set<String> SUPPORTED = Set.of(VERSION, "2025-06-18", "2025-03-26");
    private final ConnectorHttp http;
    private final String endpoint;
    private final String token;
    private final Map<String, String> headers;
    private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(24);
    private int id;

    McpSession(ConnectorHttp http, String endpoint, String token) {
        this.http = http;
        this.endpoint = endpoint;
        this.token = token;
        headers = headers(token);
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json, text/event-stream");
    }

    private void initialize() {
        var init = rpc("initialize", Map.of("protocolVersion", VERSION, "capabilities", Map.of(),
                "clientInfo", Map.of("name", "LinkMind", "version", "1.0")), () -> {});
        String protocol = init.path("protocolVersion").asString("");
        if (!SUPPORTED.contains(protocol)) throw new IllegalArgumentException("不支持此 MCP 协议版本");
        headers.put("MCP-Protocol-Version", protocol);
        var response = http.send("POST", endpoint, headers,
                JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "method", "notifications/initialized")),
                ConnectorHttp::readText, remainingMillis());
        success(response);
    }

    List<Tool> listTools() {
        initialize();
        var tools = new ArrayList<Tool>();
        var names = new HashSet<String>();
        var cursors = new HashSet<String>();
        String cursor = "";
        int size = 0;
        do {
            var page = rpc("tools/list", cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor), () -> {});
            if (!page.path("tools").isArray()) throw new IllegalArgumentException("工具目录响应无效");
            size += page.toString().length();
            if (size > ConnectorHttp.MAX_BYTES) throw new IllegalArgumentException("工具目录超过限制");
            for (JsonNode entry : page.path("tools")) {
                if (!entry.path("name").isString()) throw new IllegalArgumentException("工具缺少名称");
                String name = entry.path("name").asString("");
                if (!names.add(name) || names.size() > 2048)
                    throw new IllegalArgumentException("工具名称重复或数量超出限制");
                // This client does not advertise asynchronous task execution or server-initiated actions.
                if ("required".equals(entry.at("/execution/taskSupport").asString(""))) continue;
                var hint = entry.path("annotations").path("readOnlyHint");
                tools.add(new Tool(name, entry.path("description").asString(""), entry.path("inputSchema"),
                        hint.isBoolean() && hint.asBoolean()));
            }
            if (page.hasNonNull("nextCursor") && !page.path("nextCursor").isString())
                throw new IllegalArgumentException("工具目录游标无效");
            cursor = page.path("nextCursor").asString("");
            if (!cursors.add(cursor) || cursors.size() > 32)
                throw new IllegalArgumentException("工具目录分页异常");
        } while (!cursor.isEmpty());
        return List.copyOf(tools);
    }

    JsonNode call(String name, JsonNode arguments, Runnable beforeSend) {
        JsonNode result = rpc("tools/call", Map.of("name", name, "arguments", arguments), beforeSend);
        if (result.has("isError") && (!result.path("isError").isBoolean() || result.path("isError").asBoolean()))
            throw new IllegalArgumentException("工具报告执行异常，请核对结果");
        // Route the model-facing payload only. _meta and other extensions are not chat content.
        var visible = JSON.createObjectNode();
        if (result.path("content").isArray()) visible.set("content", result.path("content"));
        if (result.path("structuredContent").isObject()) visible.set("structuredContent", result.path("structuredContent"));
        if (visible.isEmpty()) throw new IllegalArgumentException("工具返回了无法识别的结果");
        return visible;
    }

    private long remainingMillis() {
        long millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (millis <= 0) throw new IllegalArgumentException("服务请求超时");
        return millis;
    }

    private JsonNode rpc(String method, Map<String, ?> params, Runnable beforeSend) {
        int requestId = ++id;
        String request = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "method", method,
                "params", params, "id", requestId));
        long timeout = remainingMillis();
        beforeSend.run();
        var response = http.send("POST", endpoint, headers, request,
                (input, type) -> readReply(input, type, requestId), timeout);
        success(response);
        String session = response.headers().get("mcp-session-id");
        if (session != null && method.equals("initialize")) {
            if (!session.matches("[!-~]{1,2048}")) throw new IllegalArgumentException("MCP 会话标识无效");
            headers.put("Mcp-Session-Id", session);
        }
        var reply = parse(response.body(), token);
        if (!"2.0".equals(reply.path("jsonrpc").asString("")) || !matches(reply, requestId)
                || reply.has("error") || !reply.path("result").isObject())
            throw new IllegalArgumentException("MCP 请求被拒绝或响应不匹配，请核对结果");
        return reply.path("result");
    }

    private static boolean matches(JsonNode value, int id) {
        JsonNode rpcId = value.path("id");
        return rpcId.isIntegralNumber() && rpcId.canConvertToInt() && rpcId.asInt() == id
                && (value.has("result") || value.has("error"));
    }

    // Stop at this request's reply even if the server leaves the stream open.
    private static String readReply(InputStream stream, String type, int id) throws IOException {
        if (!type.toLowerCase(Locale.ROOT).startsWith("text/event-stream"))
            return ConnectorHttp.readText(stream, type);
        var input = new BufferedInputStream(stream);
        var line = new ByteArrayOutputStream();
        var data = new StringBuilder();
        boolean cr = false;
        for (int n = 0; n < ConnectorHttp.MAX_BYTES; n++) {
            int c = input.read();
            if (c == -1) break;
            if (cr && c == '\n') {
                cr = false;
                continue;
            }
            cr = c == '\r';
            if (cr || c == '\n') {
                String field = line.toString(StandardCharsets.UTF_8);
                if (field.startsWith("\uFEFF")) field = field.substring(1);
                line.reset();
                if (field.startsWith("data:")) data.append(field.substring(5).stripLeading()).append('\n');
                if (field.isEmpty() && !data.isEmpty()) {
                    String text = data.toString();
                    if (!text.isBlank() && matches(parse(text, null), id)) return text;
                    data.setLength(0);
                }
            } else {
                line.write(c);
            }
        }
        throw new IOException("MCP event stream incomplete");
    }

    @Override public void close() {
        if (headers.containsKey("Mcp-Session-Id")) {
            try {
                http.send("DELETE", endpoint, headers, null, ConnectorHttp::readText, 1000);
            } catch (IllegalArgumentException ignored) {
                // A failed best-effort session close does not change the operation's evidence.
            }
        }
    }
}
