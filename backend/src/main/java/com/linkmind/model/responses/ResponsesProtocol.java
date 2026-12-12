package com.linkmind.model.responses;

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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

public final class ResponsesProtocol implements ModelClient.Protocol {
    private final ObjectMapper json;

    public ResponsesProtocol(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public Object request(String model, Settings settings, List<Input> inputs, List<Definition> tools, int outputTokens, boolean preview) {
        var items = new ArrayList<JsonNode>();
        for (Input input : inputs) {
            if (input.nativeItems().isEmpty()) {
                items.add(json.valueToTree(Map.of("role", input.role(), "content", input.content())));
            } else {
                items.addAll(input.nativeItems());
            }
        }
        var request = new LinkedHashMap<String, Object>();
        request.put("model", model);
        request.put("input", items);
        request.put("store", false);
        request.put("stream", true);
        var reasoning = new LinkedHashMap<String, String>();
        if (settings.reasoningEffort() != null) reasoning.put("effort", settings.reasoningEffort());
        if (preview && !"none".equals(settings.reasoningEffort())
                && !ModelCatalog.reasoningEfforts(new ModelCatalog.Choice("OpenAI", model), settings).isEmpty()) {
            reasoning.put("summary", "auto");
        }
        if (!reasoning.isEmpty()) request.put("reasoning", reasoning);
        if (outputTokens > 0) request.put("max_output_tokens", outputTokens);
        if (!tools.isEmpty()) {
            request.put("tools", tools.stream().map(tool -> Map.of("type", "function", "name", tool.name(),
                    "description", tool.description(), "parameters", tool.parameters(), "strict", true)).toList());
            request.put("tool_choice", "auto");
        }
        return request;
    }

    @Override
    public ModelClient.Stream stream(Settings settings, Predicate<String> delta, ModelClient.Reasoning reasoning) {
        return new ResponsesStream(delta, reasoning);
    }

    private static final class ResponsesStream extends ModelClient.Stream {
        private final Map<String, StringBuilder> arguments = new HashMap<>();

        ResponsesStream(Predicate<String> delta, ModelClient.Reasoning reasoning) {
            super(delta, reasoning);
        }

        @Override
        protected Result event(JsonNode event) {
            if (!event.isObject()) {
                throw new InvalidEvent();
            }
            JsonNode response = event.path("response");
            if (response.path("usage").isObject()) {
                usage = response.path("usage");
            }
            return switch (event.path("type").asString("")) {
                case "response.output_item.added" -> {
                    if ("reasoning".equals(event.path("item").path("type").asString())) {
                        thought(event.path("item").path("id").asString("reasoning") + ":0", "");
                    }
                    yield null;
                }
                case "response.reasoning_summary_text.delta", "response.reasoning_summary_part.added" -> {
                    thought(event.path("item_id").asString("reasoning") + ":" + event.path("summary_index").asInt(0),
                            event.path("delta").asString(""));
                    yield null;
                }
                case "response.output_text.delta", "response.refusal.delta" -> text(event.path("delta").asString(""));
                case "response.function_call_arguments.delta" -> {
                    var parts = arguments.computeIfAbsent(event.path("item_id").asString(""), ignored -> new StringBuilder());
                    parts.append(event.path("delta").asString(""));
                    if (parts.length() > 100_000) {
                        throw new InvalidEvent();
                    }
                    yield null;
                }
                case "response.completed" -> completed(response);
                case "response.incomplete" -> Result.failure(
                        "max_output_tokens".equals(response.path("incomplete_details").path("reason").asString())
                                ? "OUTPUT_TRUNCATED" : "MODEL_INCOMPLETE", usage);
                case "response.failed", "error" -> {
                    String code = response.path("error").path("code").asString(event.path("code").asString(""));
                    yield Result.failure("context_length_exceeded".equals(code) || "context_window_exceeded".equals(code)
                            ? "CONTEXT_FULL" : "MODEL_RESPONSE_FAILED", usage);
                }
                case "" -> throw new InvalidEvent();
                default -> null;
            };
        }

        private Result completed(JsonNode response) {
            if (!"completed".equals(response.path("status").asString()) || !response.path("output").isArray()) {
                throw new InvalidEvent();
            }
            var outputs = new ArrayList<JsonNode>();
            var calls = new ArrayList<Call>();
            for (JsonNode item : response.path("output")) {
                if ("function_call".equals(item.path("type").asString())) {
                    String id = item.path("call_id").asString("");
                    String name = item.path("name").asString("");
                    String params = item.path("arguments").asString("");
                    // 有参数分片时，与完成事件给出的整串逐字核对后再交给执行器。
                    StringBuilder parts = arguments.get(item.path("id").asString(""));
                    if (id.isBlank() || name.isBlank() || !item.path("arguments").isString()
                            || params.length() > 100_000 || (parts != null && !params.contentEquals(parts))) {
                        throw new InvalidEvent();
                    }
                    calls.add(new Call(id, name, params));
                }
                outputs.add(item);
            }
            if (calls.isEmpty()) {
                return visibleText ? new Result("STOP", usage, List.of(), List.copyOf(outputs))
                        : Result.failure("EMPTY_RESPONSE", usage);
            }
            return new Result("TOOL_CALLS", usage, List.copyOf(calls), List.copyOf(outputs));
        }
    }
}
