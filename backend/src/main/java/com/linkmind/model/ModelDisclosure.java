package com.linkmind.model;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Transient proof for one projected tool output. Keep the capability with the corresponding
 * native item through compaction. Only the actual field names, never values, enter the manifest. */
public final class ModelDisclosure {
    public record FieldSet(UUID operationId, int version, List<String> fields) {}
    public record Manifest(String protocol, List<FieldSet> receipts, int messages, int images) {}
    public interface Check {
        boolean allow(URI target, Manifest manifest);
    }

    private final UUID operationId;
    private final int version;
    private final String callId;
    private final String projected;
    private final BooleanSupplier current;

    public ModelDisclosure(UUID operationId, int version, String callId, String projected) {
        this(operationId,version,callId,projected,() -> true);
    }

    public ModelDisclosure(UUID operationId, int version, String callId, String projected, BooleanSupplier current) {
        this.current = current;
        this.operationId = operationId;
        this.version = version;
        this.callId = callId;
        this.projected = projected;
    }

    public UUID operationId() { return operationId; }

    public boolean protectedInput() { return version > 0; }

    /** Inspect the final bytes, not an estimate, a UI summary or a previous retry. */
    static Manifest inspect(ObjectMapper json, byte[] encoded, ModelCatalog.Protocol protocol,
                            String model, List<ModelClient.Input> inputs) {
        var body = json.readTree(encoded);
        boolean responses = protocol == ModelCatalog.Protocol.OPENAI_RESPONSES;
        var messages = body.path(responses ? "input" : "messages");
        if (!messages.isArray() || !model.equals(body.path("model").asString(null)))
            throw new ModelFailure("MATERIAL_UNAVAILABLE");
        var expected = inputs.stream().flatMap(input -> input.disclosures().stream()).iterator();
        var fields = new ArrayList<FieldSet>();
        int images = 0;
        for (var message : messages) {
            if (message.path("content").isArray()) {
                for (var part : message.get("content")) {
                    if (part.has("image_url")) images++;
                }
            }
            if (!"function_call_output".equals(message.path("type").asString(null))
                    && !"tool".equals(message.path("role").asString(null))) continue;
            if (!expected.hasNext()) throw new ModelFailure("MATERIAL_UNAVAILABLE");
            var permit = expected.next();
            String output = message.path(responses ? "output" : "content").asString(null);
            if (!permit.callId.equals(message.path(responses ? "call_id" : "tool_call_id").asString(null))
                    || !permit.projected.equals(output) || !permit.current.getAsBoolean())
                throw new ModelFailure("MATERIAL_UNAVAILABLE");
            if (permit.version > 0) {
                var names = new ArrayList<String>();
                collect(json.readTree(output), "", names);
                fields.add(new FieldSet(permit.operationId, permit.version, List.copyOf(names)));
            }
        }
        if (expected.hasNext()) throw new ModelFailure("MATERIAL_UNAVAILABLE");
        return new Manifest(protocol.name(), List.copyOf(fields), messages.size(), images);
    }

    private static void collect(JsonNode node, String path, List<String> fields) {
        if (node.isArray()) {
            for (JsonNode item : node) collect(item, path + "[]", fields);
        } else if (node.isObject()) {
            for (String key : node.propertyNames()) collect(node.get(key), path.isEmpty() ? key : path + "." + key, fields);
        } else if (!fields.contains(path)) {
            fields.add(path);
        }
    }
}
