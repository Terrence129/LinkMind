package com.linkmind.model;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ModelDisclosureTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void responsesChecksEveryActualTransmission() throws Exception {
        exchange(ModelCatalog.Protocol.OPENAI_RESPONSES);
    }

    @Test void deepSeekChecksEveryActualTransmission() throws Exception {
        exchange(ModelCatalog.Protocol.DEEPSEEK_CHAT);
    }

    private void exchange(ModelCatalog.Protocol protocol) throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/model", request -> {
            received.add(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] error = "{\"error\":{\"code\":\"server_error\",\"message\":\"private-error\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            request.sendResponseHeaders(503, error.length);
            try (var body = request.getResponseBody()) { body.write(error); }
        });
        server.start();
        try {
            String target = "http://127.0.0.1:" + server.getAddress().getPort() + "/model";
            var environment = new StandardEnvironment();
            environment.setActiveProfiles("replay");
            environment.getPropertySources().addFirst(new MapPropertySource("fixture", Map.of(
                    "linkmind.model.primary.url", target, "linkmind.model.primary.provider", "fixture",
                    "linkmind.model.primary.protocol", protocol.name(), "linkmind.model.primary.id", "synthetic",
                    "linkmind.model.primary.thinking", "false", "linkmind.model.primary.key", "",
                    "linkmind.model.secondary.url", "", "linkmind.model.secondary.provider", "",
                    "linkmind.model.secondary.id", "")));
            var catalog = new ModelCatalog(environment, null, "", "", 10, 4, 30);
            var choice = new ModelCatalog.Choice("fixture", "synthetic");
            var settings = catalog.settings(choice);
            var client = new ModelClient(json, catalog, null, true);
            var turn = UUID.randomUUID();
            client.begin(turn);
            try {
                var op = UUID.randomUUID();
                var call = new ModelClient.Call("call-1", "read", "{}");
                var result = new ModelClient.Result("TOOL_CALLS", null, List.of(call), List.of());
                var evidence = json.createObjectNode().put("status", "SUCCEEDED");
                evidence.putObject("receipt").put("rev", 2);
                var current = client.continuation(settings, result, List.of(evidence));
                var input = new ModelClient.Input(null, null, current.nativeItems(), List.of(),
                        List.of(new ModelDisclosure(op, 1, call.id(), evidence.toString())));
                var messages = List.of(new ModelClient.Input("user", "continue"), input);
                var prompt = client.new Prompt(choice, settings, messages, List.of(), 120, false);
                var attempts = new AtomicInteger();
                var manifests = new ArrayList<ModelDisclosure.Manifest>();
                ModelDisclosure.Check grant = (uri, sent) -> {
                    assertEquals(target, uri.toString());
                    manifests.add(sent);
                    return attempts.incrementAndGet() <= 2 && sent.images() == 0;
                };
                assertEquals("MATERIAL_UNAVAILABLE", send(client, turn, prompt).reason());
                assertTrue(received.isEmpty());
                prompt.verifyBeforeSend(grant);
                var failed = send(client, turn, prompt);
                assertEquals("MODEL_SERVICE_UNAVAILABLE", failed.reason());
                assertFalse(failed.toString().contains("private-error"));
                assertEquals("MODEL_SERVICE_UNAVAILABLE", send(client, turn, prompt.withoutTools()).reason());
                assertEquals("CONTEXT_CHANGED", send(client, turn, prompt).reason());
                assertEquals(3, attempts.get());
                assertEquals(2, received.size());
                assertEquals(received.get(0), received.get(1));
                assertEquals(protocol.name(), manifests.getFirst().protocol());
                assertEquals(List.of(new ModelDisclosure.FieldSet(op, 1, List.of("status", "receipt.rev"))),
                        manifests.getFirst().receipts());
                var body = json.readTree(received.getFirst());
                boolean responses = protocol == ModelCatalog.Protocol.OPENAI_RESPONSES;
                var tool = body.path(responses ? "input" : "messages").path(1);
                assertEquals(evidence, json.readTree(tool.path(responses ? "output" : "content").asString()));

                var image = client.new Prompt(choice, settings,
                        List.of(input.withImages(List.of("data:image/png;base64,private-image"))), List.of(), 120, false);
                image.verifyBeforeSend((uri, manifest) -> manifest.images() == 0);
                assertEquals("CONTEXT_CHANGED", send(client, turn, image).reason());
                var poisoned = client.continuation(settings, result, List.of(evidence.put("leak", "private-tool")));
                var forged = client.new Prompt(choice, settings, List.of(new ModelClient.Input(null, null,
                        poisoned.nativeItems(), List.of(), input.disclosures())), List.of(), 120, false);
                forged.verifyBeforeSend(grant);
                assertThrows(ModelFailure.class, () -> send(client, turn, forged));
                assertEquals(2, received.size());
                assertFalse(received.toString().contains("private-"));
            } finally {
                client.end(turn);
                client.stop();
            }
        } finally {
            server.stop(0);
        }
    }

    private ModelClient.Result send(ModelClient client, UUID turn, ModelClient.Prompt prompt) {
        return client.generate(turn, 3, prompt, 4000, () -> true, text -> true, null, null, () -> true);
    }
}
