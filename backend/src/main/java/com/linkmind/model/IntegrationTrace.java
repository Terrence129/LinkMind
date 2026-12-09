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

    IntegrationTrace(ObjectMapper json, Environment environment,
                     @Value("${linkmind.model.integration-trace:}") String path) throws IOException {
        this.json = json;
        if (path.isBlank() || !environment.matchesProfiles("model-integration")) {
            this.file = null;
            return;
        }
        this.file = Path.of(path);
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }

    synchronized void request(byte[] body) throws IOException {
        if (file == null) {
            return;
        }
        JsonNode request = json.readTree(body);
        redact(request);
        Files.writeString(file, json.writeValueAsString(request) + "\n", StandardOpenOption.APPEND);
    }

    private static void redact(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (String key : new String[]{"reasoning_content", "encrypted_content"}) {
                if (object.has(key)) {
                    object.put(key, "[present]");
                }
            }
            if ("reasoning".equals(object.path("type").asString()) && object.has("summary")) {
                object.remove("summary");
            }
        }
        node.forEach(IntegrationTrace::redact);
    }
}
