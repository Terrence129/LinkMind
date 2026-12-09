package com.linkmind.model;

import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

@Component
public class ModelClient {
    private final ObjectMapper json;
    private final ModelCatalog catalog;
    private final ChatProtocol chat;
    private final ResponsesProtocol responses;
    private final IntegrationTrace trace;
    private final java.util.concurrent.ScheduledExecutorService timeouts =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());

    public ModelClient(ObjectMapper json, ModelCatalog catalog, IntegrationTrace trace) {
        this.json = json;
        this.catalog = catalog;
        this.trace = trace;
        this.chat = new ChatProtocol(json);
        this.responses = new ResponsesProtocol(json);
    }

    public Result generate(Choice choice, Settings settings, List<Input> inputs, List<Definition> tools,
                           long remainingMillis, BooleanSupplier accepted, Predicate<String> delta) {
        String key = catalog.keyFor(choice, settings);
        Protocol protocol = settings.protocol() == ModelCatalog.Protocol.OPENAI_RESPONSES ? responses : chat;
        byte[] body = json.writeValueAsBytes(protocol.request(choice.model(), settings, inputs, tools));
        if (remainingMillis <= 0) {
            return Result.failure("TURN_TIMEOUT", null);
        }
        AtomicBoolean expired = new AtomicBoolean();
        try {
            var connection = (HttpURLConnection) URI.create(settings.url()).toURL().openConnection();
            var timeout = timeouts.schedule(() -> {
                expired.set(true);
                connection.disconnect();
            }, remainingMillis, TimeUnit.MILLISECONDS);
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("POST");
                connection.setConnectTimeout((int) Math.min(remainingMillis, Math.min(10, settings.idleSeconds()) * 1000L));
                connection.setReadTimeout((int) Math.min(remainingMillis, settings.idleSeconds() * 1000L));
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setRequestProperty("Accept", "text/event-stream");
                if (!key.isBlank()) {
                    connection.setRequestProperty("Authorization", "Bearer " + key);
                }
                connection.setDoOutput(true);
                // Fixed-length streaming prevents an automatic resend of this POST.
                connection.setFixedLengthStreamingMode(body.length);
                try (var output = connection.getOutputStream()) {
                    trace.request(body);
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
                    return Result.failure("CANCELLED_BY_USER", null);
                }
                try (var reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                    Result result = readStream(reader, protocol.stream(settings, delta));
                    return expired.get() ? Result.failure("TURN_TIMEOUT", result.usage()) : result;
                }
            } finally {
                timeout.cancel(false);
                connection.disconnect();
            }
        } catch (SocketTimeoutException failure) {
            throw new ModelFailure(expired.get() ? "TURN_TIMEOUT" : "STREAM_TIMEOUT");
        } catch (IOException | IllegalStateException failure) {
            throw new ModelFailure(expired.get() ? "TURN_TIMEOUT" : "MODEL_CONNECTION_LOST");
        }
    }

    private Result readStream(BufferedReader reader, Stream stream) throws IOException {
        StringBuilder event = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("data:")) {
                if (!event.isEmpty()) {
                    event.append('\n');
                }
                event.append(line.substring(5).stripLeading());
                if (event.length() > 4_000_000) {
                    return Result.failure("INVALID_STREAM", stream.usage());
                }
            }
            if (!line.isEmpty() || event.isEmpty()) {
                continue;
            }
            String data = event.toString();
            event.setLength(0);
            try {
                Result terminal = "[DONE]".equals(data) ? stream.done() : stream.event(json.readTree(data));
                if (terminal != null) {
                    return terminal;
                }
            } catch (JacksonException | InvalidEvent failure) {
                return Result.failure("INVALID_STREAM", stream.usage());
            }
        }
        return Result.failure("STREAM_CLOSED", stream.usage());
    }

    public Input continuation(Settings settings, Result result, List<JsonNode> receipts) {
        var items = new ArrayList<>(result.nativeOutput());
        for (int i = 0; i < result.calls().size(); i++) {
            String id = result.calls().get(i).id();
            String content = json.writeValueAsString(receipts.get(i));
            if (settings.protocol() == ModelCatalog.Protocol.OPENAI_RESPONSES) {
                items.add(json.valueToTree(java.util.Map.of(
                        "type", "function_call_output", "call_id", id, "output", content)));
            } else {
                items.add(json.valueToTree(java.util.Map.of(
                        "role", "tool", "tool_call_id", id, "content", content)));
            }
        }
        return new Input(null, null, List.copyOf(items));
    }

    @PreDestroy
    void stop() {
        timeouts.shutdownNow();
    }

    public record Input(String role, String content, List<JsonNode> nativeItems) {
        public Input(String role, String content) {
            this(role, content, List.of());
        }
    }

    public record Definition(String name, String description, JsonNode parameters, int version) {}
    public record Call(String id, String name, String arguments) {}
    public record Result(String reason, JsonNode usage, List<Call> calls, List<JsonNode> nativeOutput) {
        public static Result failure(String reason, JsonNode usage) {
            return new Result(reason, usage, List.of(), List.of());
        }
    }

    interface Protocol {
        Object request(String model, Settings settings, List<Input> inputs, List<Definition> tools);
        Stream stream(Settings settings, Predicate<String> delta);
    }

    abstract static class Stream {
        private final Predicate<String> delta;
        boolean visibleText;
        JsonNode usage;

        Stream(Predicate<String> delta) {
            this.delta = delta;
        }

        abstract Result event(JsonNode event);

        Result done() {
            return Result.failure("INVALID_STREAM", usage);
        }

        JsonNode usage() {
            return usage;
        }

        Result text(String text) {
            if (text.indexOf(0) >= 0) {
                throw new InvalidEvent();
            }
            visibleText |= !text.isBlank();
            return text.isEmpty() || delta.test(text) ? null : Result.failure("CANCELLED_BY_USER", usage);
        }
    }

    static final class InvalidEvent extends RuntimeException {}
}
