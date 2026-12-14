package com.linkmind.model;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;

/** Request evidence for the isolated synthetic-account profile. Never writes credential headers. */
@Component
final class IntegrationTrace {
    private final ObjectMapper json;
    private final Path file;
    private int remaining;
    private final String cutMarker;
    private final java.util.Set<String> cutModels = new java.util.HashSet<>();

    IntegrationTrace(ObjectMapper json, Environment environment,
                     @Value("${linkmind.model.integration-trace:}") String path,
                     @Value("${linkmind.replay.cut-model-stream:}") String cutMarker) throws IOException {
        this.json = json;
        this.cutMarker = cutMarker;
        if (path.isBlank() || !environment.matchesProfiles("model-integration")) {
            this.file = null;
            return;
        }
        remaining=environment.getProperty("linkmind.replay.request-limit",Integer.class,Integer.MAX_VALUE);
        this.file = Path.of(path);
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    static final class Limit extends IOException {}

    synchronized boolean request(byte[] body) throws IOException {
        if (file == null) return false;
        if (remaining<=0) throw new Limit();
        remaining--;
        JsonNode request = json.readTree(body);
        redact(request);
        String saved = json.writeValueAsString(request);
        Files.writeString(file, saved + "\n", StandardOpenOption.APPEND);
        if (cutMarker.isBlank() || !saved.contains(cutMarker)) return false;
        // Isolated acceptance only. Let the real model receive a tool result before cutting its reply.
        JsonNode input = request.has("input") ? request.path("input") : request.path("messages");
        for (JsonNode item : input) {
            if ("function_call_output".equals(item.path("type").asString(""))
                    || "tool".equals(item.path("role").asString(""))) {
                return cutModels.add(request.path("model").asString());
            }
        }
        return false;
    }

    private static void redact(JsonNode node) {
        if (node instanceof ObjectNode object) {
            if (object.has("image_url")) object.put("image_url","[image]");
            for (String key : new String[]{"reasoning_content", "encrypted_content"}) {
                if (object.has(key)) {
                    object.put(key, "[present]");
                }
            }
            if (object.path("type").isString() && "reasoning".equals(object.path("type").asString()) && object.has("summary")) {
                object.remove("summary");
            }
        }
        node.forEach(IntegrationTrace::redact);
    }
}
