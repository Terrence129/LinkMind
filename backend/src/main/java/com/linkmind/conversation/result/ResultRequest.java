package com.linkmind.conversation.result;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Decode before binding. A coercing record deserializer would accept numeric input values and duplicate keys. */
final class ResultRequest {
    private static final int LIMIT = 32 * 1024;
    private static final Set<String> COMMANDS = Set.of("apply", "end", "refresh", "hide", "reveal", "save", "deleteResearch");
    private static final Set<String> PURPOSES = Set.of("copy", "print", "export", "sharePreview", "speech");

    static JsonNode read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(LIMIT + 1);
        require(bytes.length <= LIMIT);
        String body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return ResultPlan.read(body);
    }

    static Command command(JsonNode body) {
        only(body, "commandId", "expectedRev", "baseRef", "privacyEpoch", "kind", "inputs");
        String kind = text(body, "kind", 32);
        require(COMMANDS.contains(kind));
        return new Command(uuid(text(body, "commandId", 36)), revision(body, "expectedRev"),
                uuid(text(body, "baseRef", 36)), counter(body, "privacyEpoch"), kind, inputs(body));
    }

    static Command.Preview preview(JsonNode body) {
        only(body, "expectedRev", "baseRef", "privacyEpoch", "requestSeq", "inputs");
        return new Command.Preview(revision(body, "expectedRev"), uuid(text(body, "baseRef", 36)),
                counter(body, "privacyEpoch"), counter(body, "requestSeq"), inputs(body));
    }

    static Projection.Output output(JsonNode body) {
        only(body, "revision", "privacyEpoch", "purpose", "format", "destinationRef");
        String purpose = text(body, "purpose", 32);
        String format = text(body, "format", 16);
        require(PURPOSES.contains(purpose) && Set.of("text", "markdown").contains(format));
        require("sharePreview".equals(purpose) == body.has("destinationRef"));
        UUID target = body.has("destinationRef") ? uuid(text(body, "destinationRef", 36)) : null;
        return new Projection.Output(revision(body, "revision"), counter(body, "privacyEpoch"), purpose, format, target);
    }

    static List<ResultLink.Check> checks(JsonNode body) {
        require(body.isArray());
        var checks = new ArrayList<ResultLink.Check>();
        for (var item : body) {
            only(item, "resultId", "rev", "messageId", "messageRevision", "privacyEpoch", "rightsEpoch");
            String digest = text(item, "messageRevision", 64);
            require(digest.matches("[0-9a-f]{64}"));
            checks.add(new ResultLink.Check(uuid(text(item, "resultId", 36)), revision(item, "rev"),
                    uuid(text(item, "messageId", 36)), digest, counter(item, "privacyEpoch"), text(item, "rightsEpoch", 128)));
        }
        return List.copyOf(checks);
    }

    static UUID uuid(String value) {
        require(value != null && value.length() == 36);
        var id = UUID.fromString(value);
        require(id.toString().equals(value));
        return id;
    }

    static int revision(String query) {
        require(query != null && query.matches("revision=[1-9][0-9]{0,9}"));
        long revision = Long.parseLong(query.substring("revision=".length()));
        require(revision <= Integer.MAX_VALUE);
        return (int) revision;
    }

    private static int revision(JsonNode body, String key) {
        var value = body.path(key);
        require(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0);
        return value.intValue();
    }

    private static long counter(JsonNode body, String key) {
        var value = body.path(key);
        require(value.isIntegralNumber() && value.canConvertToLong()
                && value.longValue() >= 0 && value.longValue() <= 9_007_199_254_740_991L);
        return value.longValue();
    }

    private static Map<String, String> inputs(JsonNode body) {
        var inputs = body.path("inputs");
        require(inputs.isObject());
        var result = new HashMap<String, String>();
        for (String key : inputs.propertyNames()) {
            require(ResultPlan.localId(key));
            result.put(key, text(inputs, key, 512));
        }
        return Map.copyOf(result);
    }

    private static String text(JsonNode body, String key, int max) {
        var node = body.path(key);
        require(node.isString());
        String value = node.asString();
        require(!value.isBlank() && value.length() <= max && value.codePoints().noneMatch(c ->
                Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE));
        return value;
    }

    private static void only(JsonNode body, String... allowed) {
        require(body.isObject() && Set.of(allowed).containsAll(body.propertyNames()));
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }
}
