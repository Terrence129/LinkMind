package com.linkmind.model;

import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

@Component
public class TextModel {
    private final ObjectMapper json;
    private final ModelCatalog catalog;

    public TextModel(ObjectMapper json, ModelCatalog catalog) {
        this.json = json;
        this.catalog = catalog;
    }

    public Result generate(Choice choice, Settings settings, List<Input> messages,
                           BooleanSupplier accepted, Predicate<String> delta) {
        String key = catalog.keyFor(choice, settings);
        byte[] body = json.writeValueAsBytes(Map.of(
                "model", choice.model(), "messages", messages, "stream", true,
                "stream_options", Map.of("include_usage", true)));
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create(settings.url()).toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(Math.min(10, settings.idleSeconds()) * 1000);
            connection.setReadTimeout(settings.idleSeconds() * 1000);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "text/event-stream");
            if (!key.isBlank()) {
                connection.setRequestProperty("Authorization", "Bearer " + key);
            }
            connection.setDoOutput(true);
            // Fixed-length streaming prevents HttpURLConnection from automatically resending a POST.
            connection.setFixedLengthStreamingMode(body.length);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new ModelFailure(switch (status) {
                    case 401, 403 -> "MODEL_AUTH";
                    case 429 -> "MODEL_RATE_LIMIT";
                    default -> "MODEL_HTTP_ERROR";
                });
            }
            String contentType = connection.getContentType();
            if (contentType == null || !contentType.startsWith("text/event-stream")) {
                throw new ModelFailure("INVALID_STREAM");
            }
            if (!accepted.getAsBoolean()) {
                return new Result("CANCELLED_BY_USER", null);
            }
            try (var reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                return readStream(reader, delta);
            }
        } catch (SocketTimeoutException timeout) {
            throw new ModelFailure("STREAM_TIMEOUT");
        } catch (IOException failure) {
            throw new ModelFailure("MODEL_CONNECTION_LOST");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private Result readStream(BufferedReader reader, Predicate<String> append) throws IOException {
        StringBuilder event = new StringBuilder();
        String finish = null;
        JsonNode usage = null;
        boolean visibleText = false;
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (!event.isEmpty()) {
                    event.append('\n');
                }
                event.append(line.substring(5).stripLeading());
            }
            if (!line.isEmpty() || event.isEmpty()) {
                continue;
            }
            String data = event.toString();
            event.setLength(0);
            if (data.equals("[DONE]")) {
                return new Result(endReason(finish, visibleText), usage);
            }

            JsonNode chunk;
            try {
                chunk = json.readTree(data);
            } catch (tools.jackson.core.JacksonException malformed) {
                return new Result("INVALID_STREAM", usage);
            }
            if (chunk.hasNonNull("error") || !chunk.isObject()) {
                return new Result("INVALID_STREAM", usage);
            }
            if (chunk.path("usage").isObject()) {
                usage = chunk.path("usage");
            }
            JsonNode choice = chunk.path("choices").path(0);
            JsonNode change = choice.path("delta");
            if (change.hasNonNull("tool_calls") || change.hasNonNull("function_call")) {
                return new Result("UNSUPPORTED_OUTPUT", usage);
            }
            String text = change.path("content").asString("");
            if (!text.isEmpty()) {
                if (text.indexOf(0) >= 0) {
                    return new Result("INVALID_STREAM", usage);
                }
                visibleText |= !text.isBlank();
                if (!append.test(text)) {
                    return new Result("CANCELLED_BY_USER", usage);
                }
            }
            if (choice.hasNonNull("finish_reason")) {
                finish = choice.path("finish_reason").asString();
            }
        }
        return new Result("STREAM_CLOSED", usage);
    }

    private static String endReason(String finish, boolean visibleText) {
        if (finish == null) {
            return "STREAM_CLOSED";
        }
        return switch (finish) {
            case "stop" -> visibleText ? "STOP" : "EMPTY_RESPONSE";
            case "length" -> "OUTPUT_TRUNCATED";
            default -> "UNSUPPORTED_OUTPUT";
        };
    }

    public record Input(String role, String content) {}
    public record Result(String reason, JsonNode usage) {}
}
