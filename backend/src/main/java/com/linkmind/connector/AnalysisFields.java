package com.linkmind.connector;

import tools.jackson.databind.JsonNode;
import static com.linkmind.connector.protocol.ConnectorTransport.parseArguments;
import java.util.*;

/** v1 accepts JSON pointers into a delivered receipt. Remove every leaf not explicitly allowed. */
final class AnalysisFields {
    private AnalysisFields() {}

    static Optional<ConnectorMapper.Evidence> restrict(ConnectorMapper.AnalysisRead read) {
        try {
            JsonNode data = parseArguments(read.data());
            for (JsonNode node : List.of(data, data.path("data"))) {
                if (node.has("code") && (!node.path("code").isIntegralNumber() || !node.path("code").asString().equals("0"))
                        || node.path("isError").asBoolean(false) || node.hasNonNull("error")
                        || node.has("success") && (!node.path("success").isBoolean() || !node.path("success").asBoolean(false)) || node.path("truncated").asBoolean(false))
                    return Optional.empty();
            }
            var paths = new HashSet<String>();
            for (var path : parseArguments(read.paths())) if (path.isString()) paths.add(path.asString());
            if (!project(data, "", paths, 0)) return Optional.empty();
            return Optional.of(new ConnectorMapper.Evidence(read.source(),read.tool(),read.received(),data.toString()));
        } catch (RuntimeException malformed) {
            return Optional.empty();
        }
    }

    private static boolean project(JsonNode node, String pointer, Set<String> paths, int depth) {
        if (depth > 16) return false;
        boolean retained = false;
        if (node instanceof tools.jackson.databind.node.ObjectNode object) {
            for (var key : List.copyOf(object.propertyNames())) {
                if (project(object.get(key), pointer + "/" + key.replace("~","~0").replace("/","~1"),paths,depth+1))
                    retained = true;
                else object.remove(key);
            }
        } else if (node instanceof tools.jackson.databind.node.ArrayNode array) {
            for (int i=0;i<array.size();i++) {
                if (project(array.get(i),pointer+"/"+i,paths,depth+1)) retained = true;
                else array.set(i,array.nullNode());
            }
        } else return paths.contains(pointer) && (node.isNumber() || node.isString());
        return retained;
    }
}
