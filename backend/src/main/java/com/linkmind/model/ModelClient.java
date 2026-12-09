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
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

@Component
public class ModelClient {
    private final ObjectMapper json;
    private final ModelCatalog catalog;
    private final ChatProtocol chat;
    private final ResponsesProtocol responses;
    private final IntegrationTrace trace;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ConcurrentHashMap<UUID, Execution> executions = new ConcurrentHashMap<>();
    private final ExecutorService disconnects = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledThreadPoolExecutor timeouts =
            new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().factory());

    public ModelClient(ObjectMapper json, ModelCatalog catalog, IntegrationTrace trace) {
        this.json = json;
        this.catalog = catalog;
        this.trace = trace;
        this.chat = new ChatProtocol(json);
        this.responses = new ResponsesProtocol(json);
        timeouts.setRemoveOnCancelPolicy(true);
    }

    public void begin(UUID turnId) {
        executions.put(turnId, new Execution());
    }

    public void end(UUID turnId) {
        executions.remove(turnId);
    }

    public void cancel(UUID turnId) {
        Execution execution = executions.get(turnId);
        if (execution == null) return;
        synchronized (execution) {
            execution.cancelled = true;
            if (execution.request != null) abort(execution.request, "CANCELLED_BY_USER");
        }
    }

    public void steer(UUID turnId, long through) {
        Execution execution = executions.get(turnId);
        if (execution == null) return;
        synchronized (execution) {
            execution.steerThrough = Math.max(execution.steerThrough, through);
            if (execution.request != null && execution.request.cutoff < through) {
                abort(execution.request, "STEERED");
            }
        }
    }

    private void abort(Request request, String reason) {
        if (!request.reason.compareAndSet(null, reason)) return;
        disconnects.execute(() -> {
            var headers = request.headers;
            if (headers != null) headers.cancel(true);
            closeBody(request.response);
        });
    }

    private static void closeBody(HttpResponse<InputStream> response) {
        if (response == null) return;
        try {
            response.body().close();
        } catch (IOException ignored) {
            // The provider stream has already ended.
        }
    }

    public int estimate(Choice choice, Settings settings, List<Input> inputs, List<Definition> tools, int outputTokens) {
        byte[] body = json.writeValueAsBytes(protocol(settings).request(choice.model(), settings, inputs, tools, outputTokens));
        // Estimate the routed JSON, including tool schemas and native continuation items.
        int tokens = 0;
        int ascii = 0;
        for (byte value : body) {
            if (value >= 0) {
                ascii++;
            } else if ((value & 0xc0) != 0x80) {
                tokens += (value & 0xf0) == 0xf0 ? 3 : 2;
            }
        }
        return tokens + (ascii + 2) / 3;
    }

    private Protocol protocol(Settings settings) {
        return settings.protocol() == ModelCatalog.Protocol.OPENAI_RESPONSES ? responses : chat;
    }

    public Result generate(UUID turnId, long cutoff, Choice choice, Settings settings, List<Input> inputs,
                           List<Definition> tools, int outputTokens, long remainingMillis,
                           BooleanSupplier accepted, Predicate<String> delta) {
        Execution execution = executions.get(turnId);
        if (execution == null) return Result.failure("CANCELLED_BY_USER", null);
        if (remainingMillis <= 0) return Result.failure("TURN_TIMEOUT", null);

        String key = catalog.keyFor(choice, settings);
        Protocol protocol = protocol(settings);
        byte[] body = json.writeValueAsBytes(protocol.request(choice.model(), settings, inputs, tools, outputTokens));
        var builder = HttpRequest.newBuilder(URI.create(settings.url()))
                .timeout(Duration.ofMillis(Math.min(remainingMillis, settings.idleSeconds() * 1000L)))
                .header("Content-Type", "application/json").header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (!key.isBlank()) builder.header("Authorization", "Bearer " + key);
        HttpRequest outgoing = builder.build();

        Request request = new Request(cutoff);
        synchronized (execution) {
            if (execution.cancelled) return Result.failure("CANCELLED_BY_USER", null);
            if (execution.steerThrough > cutoff) return Result.failure("STEERED", null);
            execution.request = request;
        }
        long idleNanos = TimeUnit.SECONDS.toNanos(settings.idleSeconds());
        var idle = timeouts.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - request.lastRead >= idleNanos) abort(request, "STREAM_TIMEOUT");
        }, 250, 250, TimeUnit.MILLISECONDS);
        var deadline = timeouts.schedule(() -> abort(request, "TURN_TIMEOUT"), remainingMillis, TimeUnit.MILLISECONDS);

        AtomicBoolean textArrived = new AtomicBoolean();
        Stream stream = protocol.stream(settings, text -> {
            boolean kept = request.reason.get() == null && delta.test(text);
            if (kept && !text.isEmpty()) textArrived.set(true);
            return kept;
        });
        try {
            String aborted = request.reason.get();
            if (aborted != null) return Result.failure(aborted, null);
            boolean cutAfterText = trace.request(body);
            request.headers = http.sendAsync(outgoing, HttpResponse.BodyHandlers.ofInputStream());
            if (request.reason.get() != null) request.headers.cancel(true);
            HttpResponse<InputStream> response = request.headers.get();
            request.response = response;
            aborted = request.reason.get();
            if (aborted != null) return Result.failure(aborted, null);

            int status = response.statusCode();
            if (status != 200) {
                return Result.failure(switch (status) {
                    case 401, 403 -> "MODEL_AUTH";
                    case 429 -> "MODEL_RATE_LIMIT";
                    case 400, 413, 422 -> contextError(response);
                    default -> "MODEL_HTTP_ERROR";
                }, null);
            }
            if (!response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                return Result.failure("INVALID_STREAM", null);
            }
            if (!accepted.getAsBoolean()) return Result.failure("CANCELLED_BY_USER", null);

            try (var reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                Result result = readStream(reader, stream, () -> cutAfterText && textArrived.get(), request);
                aborted = request.reason.get();
                return aborted == null ? result : Result.failure(aborted, result.usage());
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            abort(request, "CANCELLED_BY_USER");
            return Result.failure(request.reason.get(), stream.usage());
        } catch (IOException | ExecutionException | CancellationException failure) {
            String reason = request.reason.get();
            if (reason == null) {
                reason = failure.getCause() instanceof HttpTimeoutException ? "STREAM_TIMEOUT" : "MODEL_CONNECTION_LOST";
            }
            return Result.failure(reason, stream.usage());
        } finally {
            idle.cancel(false);
            deadline.cancel(false);
            synchronized (execution) {
                execution.request = null;
            }
            closeBody(request.response);
        }
    }

    private String contextError(HttpResponse<InputStream> response) {
        try {
            var error = json.readTree(response.body().readNBytes(16_384)).path("error");
            String code = error.path("code").asString("");
            if (code.equals("context_length_exceeded") || code.equals("context_window_exceeded")
                    || code.equals("maximum_context_length_exceeded")
                    || (error.path("type").asString("").equals("invalid_request_error")
                        && error.path("message").asString("").contains("maximum context length"))) return "CONTEXT_FULL";
        } catch (IOException | JacksonException ignored) {
            // Preserve the generic upstream error for an unreadable response body.
        }
        return response.statusCode() == 413 ? "CONTEXT_FULL" : "MODEL_HTTP_ERROR";
    }

    private Result readStream(BufferedReader reader, Stream stream, BooleanSupplier cutAfterText,
                              Request request) throws IOException {
        StringBuilder event = new StringBuilder();
        String line;
        while (request.reason.get() == null && (line = reader.readLine()) != null) {
            request.lastRead = System.nanoTime();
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
                if (cutAfterText.getAsBoolean()) break;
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
        http.shutdownNow();
        disconnects.shutdownNow();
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
        Object request(String model, Settings settings, List<Input> inputs, List<Definition> tools, int outputTokens);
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

    private static final class Execution {
        boolean cancelled;
        long steerThrough;
        Request request;
    }

    private static final class Request {
        final long cutoff;
        final AtomicReference<String> reason = new AtomicReference<>();
        volatile long lastRead = System.nanoTime();
        volatile CompletableFuture<HttpResponse<InputStream>> headers;
        volatile HttpResponse<InputStream> response;

        Request(long cutoff) {
            this.cutoff = cutoff;
        }
    }

    static final class InvalidEvent extends RuntimeException {}
}
