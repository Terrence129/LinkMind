package com.linkmind.model.chat;

import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelClient.Call;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelClient.Input;
import com.linkmind.model.ModelClient.InvalidEvent;
import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

public final class ChatProtocol implements ModelClient.Protocol {
    private final ObjectMapper json;

    public ChatProtocol(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public Object request(String model, Settings settings, List<Input> inputs, List<Definition> tools, int outputTokens, boolean preview) {
        var messages = new ArrayList<JsonNode>();
        for (Input input : inputs) {
            input.appendTo(messages, json, false);
        }
        if (settings.protocol() == ModelCatalog.Protocol.DEEPSEEK_CHAT && !messages.isEmpty()) {
            var tail = messages.getLast();
            // A saved partial answer is historical context. Request a fresh assistant message on the standard endpoint.
            if ("assistant".equals(tail.path("role").asString("")) && !tail.has("tool_calls")) {
                messages.add(json.valueToTree(Map.of("role", "user",
                        "content", "Please continue the current request, using any already verified results.")));
            }
        }
        var request = new LinkedHashMap<String, Object>();
        request.put("model", model);
        request.put("messages", messages);
        request.put("stream", true);
        if (outputTokens > 0) request.put("max_tokens", outputTokens);
        request.put("stream_options", Map.of("include_usage", true));
        if (settings.protocol() == ModelCatalog.Protocol.DEEPSEEK_CHAT) {
            request.put("thinking", Map.of("type", settings.thinking() ? "enabled" : "disabled"));
            if (settings.thinking() && settings.reasoningEffort() != null) {
                request.put("reasoning_effort", settings.reasoningEffort());
            }
        }
        if (!tools.isEmpty()) {
            request.put("tools", tools.stream().map(tool -> Map.of("type", "function", "function", Map.of(
                    "name", tool.name(), "description", tool.description(), "parameters", tool.parameters()))).toList());
            request.put("tool_choice", "auto");
        }
        return request;
    }

    @Override
    public ModelClient.Stream stream(Settings settings, Predicate<String> delta, ModelClient.Reasoning reasoning) {
        return new ChatStream(delta, reasoning, settings.protocol() == ModelCatalog.Protocol.DEEPSEEK_CHAT);
    }

    private final class ChatStream extends ModelClient.Stream {
        private final boolean supportsTools;
        private final Map<Integer, Fragments> fragments = new TreeMap<>();
        private final StringBuilder content = new StringBuilder();
        private final StringBuilder reasoning = new StringBuilder();
        private String finish;
        private final DeepSeekText visible;

        ChatStream(Predicate<String> delta, ModelClient.Reasoning preview, boolean supportsTools) {
            super(delta, preview);
            this.supportsTools = supportsTools;
            this.visible = supportsTools ? new DeepSeekText() : null;
        }

        @Override
        protected Result event(JsonNode event) {
            if (event.hasNonNull("error")) return com.linkmind.model.ModelFault.stream(event,event.path("error"),usage);
            if (!event.isObject()) {
                throw new InvalidEvent();
            }
            if (event.path("usage").isObject()) {
                usage = event.path("usage");
            }
            JsonNode choice = event.path("choices").path(0);
            JsonNode delta = choice.path("delta");
            if (choice.hasNonNull("finish_reason")) {
                finish = choice.path("finish_reason").asString();
            }
            if (delta.hasNonNull("function_call") || (!supportsTools && delta.hasNonNull("tool_calls"))) {
                return Result.failure("UNSUPPORTED_OUTPUT", usage);
            }
            if (delta.hasNonNull("tool_calls")) {
                if (!delta.path("tool_calls").isArray()) {
                    throw new InvalidEvent();
                }
                for (JsonNode part : delta.path("tool_calls")) {
                    int index = part.path("index").asInt(-1);
                    if (index < 0 || index >= 128) {
                        throw new InvalidEvent();
                    }
                    fragments.computeIfAbsent(index, ignored -> new Fragments()).append(part);
                }
            }
            String next = delta.path("content").asString("");
            if (visible != null) next = visible.accept(next, false);
            content.append(next);
            if (supportsTools) {
                String thought = delta.path("reasoning_content").asString("");
                reasoning.append(thought);
                if (!thought.isEmpty()) thought("thinking", thought);
            }
            return text(next);
        }

        @Override
        protected Result done() {
            if (finish == null) {
                return Result.failure("STREAM_CLOSED", usage);
            }
            if (visible != null) {
                String tail = visible.accept("", true);
                content.append(tail);
                var interrupted = text(tail);
                if (interrupted != null) return interrupted;
            }
            return switch (finish) {
                case "length" -> Result.failure("OUTPUT_TRUNCATED", usage);
                case "stop" -> !fragments.isEmpty() ? Result.failure("INVALID_STREAM", usage)
                        : !visibleText ? Result.failure("EMPTY_RESPONSE", usage)
                        : new Result("STOP", usage, List.of(), supportsTools ? List.of(assistant()) : List.of());
                case "tool_calls" -> toolResult();
                default -> Result.failure("UNSUPPORTED_OUTPUT", usage);
            };
        }

        private Result toolResult() {
            if (fragments.isEmpty()) {
                throw new InvalidEvent();
            }
            List<Call> calls = fragments.values().stream().map(Fragments::call).toList();
            var message = assistant();
            var toolCalls = message.putArray("tool_calls");
            for (Call call : calls) {
                toolCalls.addObject().put("id", call.id()).put("type", "function").putObject("function")
                        .put("name", call.name()).put("arguments", call.arguments());
            }
            return new Result("TOOL_CALLS", usage, calls, List.of(message));
        }

        private tools.jackson.databind.node.ObjectNode assistant() {
            var message = json.createObjectNode().put("role", "assistant").put("content", content.toString());
            if (!reasoning.isEmpty() || !fragments.isEmpty()) {
                message.put("reasoning_content", reasoning.toString());
            }
            return message;
        }
    }

    private static final class Fragments {
        private String id;
        private final StringBuilder name = new StringBuilder();
        private final StringBuilder arguments = new StringBuilder();

        void append(JsonNode part) {
            if (part.hasNonNull("type") && !"function".equals(part.path("type").asString())) {
                throw new InvalidEvent();
            }
            if (part.hasNonNull("id")) {
                String next = part.path("id").asString("");
                if (id != null && !id.equals(next)) {
                    throw new InvalidEvent();
                }
                id = next;
            }
            name.append(part.path("function").path("name").asString(""));
            arguments.append(part.path("function").path("arguments").asString(""));
            if (arguments.length() > 100_000) {
                throw new InvalidEvent();
            }
        }

        Call call() {
            if (id == null || id.isBlank() || name.isEmpty()) {
                throw new InvalidEvent();
            }
            return new Call(id, name.toString(), arguments.toString());
        }
    }
}
