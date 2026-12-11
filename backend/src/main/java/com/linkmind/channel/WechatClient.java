package com.linkmind.channel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

@Component
final class WechatClient {
    private final String base;
    private final String key;
    private final ObjectMapper json;

    WechatClient(@Value("${linkmind.wechat.port}") int port, @Value("${linkmind.wechat.key}") String key,
                 ObjectMapper json) {
        this.base = "http://127.0.0.1:" + port + "/v1/accounts";
        this.key = key.strip();
        this.json = json;
    }

    boolean configured() {
        return !key.isEmpty();
    }

    JsonNode accounts() {
        return request("", null, null);
    }

    JsonNode read(String account, String path) {
        return request("/" + segment(account) + path, null, null);
    }

    long newest(String account) {
        return Long.parseLong(read(account, "/events?newest=true&limit=1").path("nextCursor").asString());
    }

    JsonNode send(String account, String target, String text, String operation) {
        return request("/" + segment(account) + "/sends",
                json.writeValueAsBytes(Map.of("threadId", target, "text", text)), operation);
    }

    void stream(String account, long cursor, Consumer<JsonNode> accept, Runnable heartbeat) {
        HttpURLConnection connection = open("/" + segment(account) + "/events/stream?after=" + cursor, "text/event-stream");
        connection.setReadTimeout(23000);
        try (var body = response(connection);
             var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            var data = new StringBuilder();
            boolean error = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    data.append(line.substring(5).stripLeading());
                } else if (line.equals("event: error")) {
                    error = true;
                } else if (line.isEmpty()) {
                    heartbeat.run();
                    if (!data.isEmpty()) {
                        JsonNode event = json.readTree(data.toString());
                        if (error) throw new Unavailable(410);
                        accept.accept(event);
                    }
                    data.setLength(0);
                    error = false;
                }
            }
        } catch (IOException failure) {
            throw new Unavailable(0);
        } finally {
            connection.disconnect();
        }
    }

    private JsonNode request(String path, byte[] payload, String operation) {
        HttpURLConnection connection = open(path, "application/json");
        try {
            if (payload != null) {
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("Idempotency-Key", operation);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(payload.length);
                try (var body = connection.getOutputStream()) {
                    body.write(payload);
                }
            }
            try (var body = response(connection)) {
                return json.readTree(body);
            }
        } catch (IOException failure) {
            throw new Unavailable(0);
        } finally {
            connection.disconnect();
        }
    }

    private HttpURLConnection open(String path, String accept) {
        try {
            var connection = (HttpURLConnection) URI.create(base + path).toURL().openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(3500);
            connection.setRequestProperty("Accept", accept);
            connection.setRequestProperty("Authorization", "Bearer " + key);
            return connection;
        } catch (IOException failure) {
            throw new Unavailable(0);
        }
    }

    private static InputStream response(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status >= 200 && status < 300) return connection.getInputStream();
        throw new Unavailable(status);
    }

    static String segment(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static final class Unavailable extends RuntimeException {
        final int status;

        Unavailable(int status) {
            super("Agent WeChat request unavailable (" + status + ")");
            this.status = status;
        }
    }
}
