package com.linkmind.connector.execution;

import com.linkmind.Sha256;
import com.linkmind.connector.protocol.ConnectorTransport;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.function.Function;

/** One approved snapshot. A retry starts at the original arguments and only complete results replace the baseline. */
record WatchSnapshot(JsonNode data, int pages, boolean more) {
    private static final int MAX_PAGES = 8;
    private static final Map<String,String> TOKENS = Map.of("pageToken", "nextPageToken", "cursor", "nextCursor");

    static String pageField(ConnectorTransport.Tool tool, JsonNode arguments) {
        if (!tool.readOnly() || tool.destructive() || TOKENS.keySet().stream().anyMatch(arguments::has)) return null;
        var schema = ConnectorTransport.localParameters(tool).path("properties");
        var candidates = TOKENS.keySet().stream()
                .filter(k -> "string".equals(schema.path(k).path("type").asString(""))).toList();
        return candidates.size()==1 ? candidates.getFirst() : null;
    }

    static WatchSnapshot collect(JsonNode original, String field, Function<JsonNode,JsonNode> fetch) {
        var pages = JsonNodeFactory.instance.arrayNode();
        var seen = new HashSet<String>();
        JsonNode args = original;
        int length = 0;
        while (true) {
            JsonNode result = fetch.apply(args).deepCopy();
            var page = result.path("structuredContent").isObject() ? result.path("structuredContent") : result;
            var keys = TOKENS.values().stream().filter(page::hasNonNull)
                    .filter(key -> !page.path(key).isString() || !page.path(key).asString().isEmpty()).toList();
            boolean more = !keys.isEmpty();
            var next = more ? page.path(keys.getFirst()) : null;
            // Opaque cursors can rotate without any changes in the records.
            if (page instanceof ObjectNode body) TOKENS.values().forEach(body::remove);
            if (field==null) return new WatchSnapshot(result,1,more);
            if (more && (keys.size()!=1 || !keys.getFirst().equals(TOKENS.get(field)) || !next.isString()
                    || next.asString().isBlank() || next.asString().length()>4096 || !seen.add(next.asString())))
                throw new Incomplete();
            pages.add(result);
            length+=result.toString().length();
            int delimiters = pages.size()==1 ? 0 : pages.size()+1;
            if (length+delimiters>32000) throw new Incomplete();
            if (!more) return new WatchSnapshot(pages.size()==1 ? result : pages, pages.size(), false);
            if (pages.size()>=MAX_PAGES) throw new Incomplete();
            args = ((ObjectNode)original).deepCopy().put(field, next.asString());
        }
    }

    // Object key order and the order of identified records do not establish a change.
    static String digest(JsonNode data) {
        return Sha256.hex(canonical(data).toString());
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var object = JsonNodeFactory.instance.objectNode();
            for (String key : new TreeSet<>(value.propertyNames())) object.set(key, canonical(value.path(key)));
            return object;
        }
        if (!value.isArray()) return value;
        var elements = new ArrayList<JsonNode>();
        for (var child : value) elements.add(canonical(child));
        if (elements.stream().allMatch(e -> e.path("id").isString() || e.path("id").isIntegralNumber()))
            elements.sort(Comparator.comparing(JsonNode::toString));
        return JsonNodeFactory.instance.arrayNode().addAll(elements);
    }

    static class Incomplete extends IllegalArgumentException {}
}
