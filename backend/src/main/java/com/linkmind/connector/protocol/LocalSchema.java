package com.linkmind.connector.protocol;

import tools.jackson.databind.JsonNode;

import java.util.Set;

import static com.linkmind.connector.protocol.ConnectorTransport.JSON;

/** Resolve bounded local JSON pointers only. Validation never dereferences an external URI. */
final class LocalSchema {
    private static final Set<String> FORBIDDEN = Set.of("$dynamicRef", "$recursiveRef", "$id",
            "patternProperties", "pattern", "contentSchema");
    private final JsonNode root;
    private int remaining = 12000;
    private int characters = 256 * 1024;

    LocalSchema(JsonNode root) { this.root = root; }

    JsonNode expand(JsonNode schema) { return expand(schema, 0, false); }

    private JsonNode expand(JsonNode node, int depth, boolean propertyNames) {
        if (depth > 32 || --remaining < 0 || node.isMissingNode())
            throw new IllegalArgumentException("参数定义过于复杂或引用无法解析");
        if (node.isObject()) {
            if (!propertyNames && node.has("$ref")) {
                String ref = node.path("$ref").asString("");
                if (!ref.startsWith("#/") || node.propertyNames().stream()
                        .anyMatch(k -> !Set.of("$ref", "description", "summary").contains(k)))
                    throw new IllegalArgumentException("仅支持独立的文档内引用");
                return expand(root.at(ref.substring(1)), depth + 1, false);
            }
            var result = JSON.createObjectNode();
            for (var entry : node.properties()) {
                var key = entry.getKey();
                // The validator's default Java regular expressions are unsafe for arbitrary remote patterns.
                if (!propertyNames && FORBIDDEN.contains(key)) throw new IllegalArgumentException("暂不支持正则或动态引用");
                if (propertyNames || !key.equals("$defs") && !key.equals("definitions")) {
                    charge(key.length());
                    boolean names = !propertyNames && (key.equals("properties") || key.equals("dependentSchemas"));
                    result.set(key, expand(entry.getValue(), depth + 1, names));
                }
            }
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            for (JsonNode child : node) result.add(expand(child, depth + 1, false));
            return result;
        }
        charge(node.asString("").length());
        return node;
    }

    private void charge(int length) {
        characters -= length;
        if (characters < 0) throw new IllegalArgumentException("参数定义超出限制");
    }
}
