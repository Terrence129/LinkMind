package com.linkmind.model;

import com.linkmind.model.responses.ResponsesProtocol;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ModelFaultTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void failedStreamHasBoundedMetadataAndPreservesUsage() {
        var stream = new ResponsesProtocol(json).stream(null,s -> true,null);
        var failure = stream.event(json.readTree("""
                {"type":"response.failed","request_id":"req_sample123","response":{"usage":{"input_tokens":123},
                  "error":{"code":"server_error","message":"private content","retry_after":"4"}}}
                """));
        assertEquals("MODEL_SERVICE_UNAVAILABLE",failure.reason());
        assertEquals(123,failure.usage().path("input_tokens").asInt());
        assertEquals(new ModelFault(failure.reason(),null,"server_error","req_sample123",4000L),failure.fault());
        assertFalse(failure.toString().contains("private content"));
    }

    @Test void quotaAndCredentialFailuresDoNotBecomeRateLimitRetries() {
        var quota = json.createObjectNode().put("code","insufficient_quota");
        assertEquals("MODEL_QUOTA", ModelFault.classify(429,quota,null,null).reason());
        assertEquals("MODEL_AUTH", ModelFault.classify(403,quota,null,null).reason());
        var opaque = json.createObjectNode().put("code","private_content");
        var failure = ModelFault.classify(503,opaque,"not an id",null);
        assertNull(failure.providerCode());
        assertNull(failure.requestId());
        assertEquals("MODEL_SERVICE_UNAVAILABLE", failure.reason());
        assertEquals("MODEL_RATE_LIMIT",ModelFault.classify(429,opaque,null,null).reason());
        assertFalse(ModelFault.recoverable(ModelFault.classify(400,opaque,null,null).reason()));
    }

    @Test void supportsBothRetryAfterFormsAndDoesNotWrapOnOverflow() {
        Instant now=Instant.parse("2026-01-01T00:00:00Z");
        assertEquals(3000L,ModelFault.delay("Thu, 01 Jan 2026 00:00:03 GMT",now));
        assertEquals(8000L,ModelFault.delay("8",now));
        assertEquals(Long.MAX_VALUE,ModelFault.delay("999999999999999999999",now));
        assertNull(ModelFault.delay("invalid",now));
    }

    @Test void promptReusesOnlyItsOwnBytesAndKeepsImagesOutOfTextEstimates() {
        var client = new ModelClient(json, null, null, false);
        try {
            var choice = new ModelCatalog.Choice("OpenAI", "fixture");
            var settings = new ModelCatalog.Settings("", 10, ModelCatalog.Protocol.OPENAI_RESPONSES, false, 4, 60);
            var message = new ModelClient.Input("user", "测试");
            var tool = new ModelClient.Definition("sample", "read", json.createObjectNode(), 1);
            var prompt = client.new Prompt(choice, settings, java.util.List.of(message), java.util.List.of(tool), 100, true);
            byte[] body = prompt.body();
            int estimate = prompt.estimate();
            assertSame(body, prompt.body());
            assertTrue(json.readTree(body).has("tools"));
            assertFalse(json.readTree(prompt.withoutTools().body()).has("tools"));
            var image = message.withImages(java.util.List.of("data:image/png;base64,test"));
            var vision = client.new Prompt(choice, settings, java.util.List.of(image), java.util.List.of(tool), 100, true);
            assertEquals(estimate + 2048, vision.estimate());
            assertTrue(json.readTree(vision.body()).at("/input/0/content/1/image_url").asString().endsWith("test"));
        } finally {
            client.stop();
        }
    }

    @Test void cancellationAndNewerMessagesStopBackoff() {
        var client = new ModelClient(json,null,null,false);
        var turn = UUID.randomUUID();
        client.begin(turn);
        try {
            client.steer(turn,5);
            assertEquals("STEERED",client.waitForRetry(turn,4,3000));
            assertNull(client.waitForRetry(turn,5,1));
            client.cancel(turn);
            assertEquals("CANCELLED_BY_USER",client.waitForRetry(turn,5,3000));
        } finally {
            client.end(turn);
        }
    }
}
