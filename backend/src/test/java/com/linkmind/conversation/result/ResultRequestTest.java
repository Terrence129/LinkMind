package com.linkmind.conversation.result;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ResultRequestTest {
    private static final String ID = "10000000-0000-4000-a000-000000000005";
    private static final String INPUT = """
            {"expectedRev":2,"baseRef":"%s","privacyEpoch":0,"inputs":{"shock":"0.10"},
            """.formatted(ID);
    private static final String COMMAND = INPUT + "\"commandId\":\"" + ID + "\",\"kind\":\"apply\"}";
    private static final String PREVIEW = INPUT + "\"requestSeq\":7}";

    private static JsonNode read(String text) throws IOException {
        return ResultRequest.read(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void sharedCommandRetainsDecimalStrings() throws IOException {
        var body = ResultRequest.read(getClass().getResourceAsStream("command.json"));
        var command = ResultRequest.command(body);
        assertEquals(UUID.fromString(ID), command.commandId());
        assertEquals(2, command.expectedRev());
        assertEquals(3, command.privacyEpoch());
        assertEquals("apply", command.kind());
        assertEquals(Map.of("hkPriceShock", "0.10"), command.inputs());
    }

    @Test void noCoercionOrClientSpecifiedIdentityOrPlan() throws IOException {
        assertEquals(7, ResultRequest.preview(read(PREVIEW)).requestSeq());
        assertThrows(IllegalArgumentException.class, () -> ResultRequest.command(read(PREVIEW)));
        assertThrows(IllegalArgumentException.class, () -> ResultRequest.preview(read(COMMAND)));
        for (String invalid : List.of(
                COMMAND.replace("\"kind\":", "\"owner\":\"other\",\"kind\":"),
                COMMAND.replace("\"kind\":", "\"plan\":{},\"kind\":"),
                COMMAND.replace("\"kind\":", "\"kind\":\"hide\",\"kind\":"),
                COMMAND.replace("\"apply\"", "\"send\""),
                COMMAND.replace("\"inputs\"", "\"params\""),
                COMMAND.replace("\"0.10\"", "0.10"),
                COMMAND.replace("\"0.10\"", "{\"value\":1}"),
                COMMAND.replace("shock", "__proto__"),
                COMMAND.replace("shock", "x/y"),
                COMMAND.replace("0.10", "\\u0000"),
                COMMAND.replace("0.10", "\\ud800"),
                COMMAND.replace("0.10", "a".repeat(513)),
                COMMAND.replace(ID, "1-0-0-0-1"),
                COMMAND + "{}")) {
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.command(read(invalid)));
        }
    }

    @Test void exactNonnegativeCountersAndPositiveRevisions() throws IOException {
        for (String wrong : List.of("null", "-1", "1.0", "1e2", "\"2\"", "false", "9007199254740992", "99999999999999999999")) {
            String seq = PREVIEW.replace(":7}", ":" + wrong + "}");
            String epoch = PREVIEW.replace(":0,", ":" + wrong + ",");
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.preview(read(seq)));
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.preview(read(epoch)));
        }
        for (String wrong : List.of("0", "-1", "2.0", "2147483648", "\"1\"")) {
            String body = PREVIEW.replace(":2,", ":" + wrong + ",");
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.preview(read(body)));
        }
        assertEquals(2, ResultRequest.revision("revision=2"));
        for (String query : List.of("", "revision=1&revision=2", "rev=2", "revision=-1", "revision=0",
                "revision=2147483648", "revision=1&owner=other")) {
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.revision(query));
        }
    }

    @Test void rejectMalformedUtf8AndBoundStreamEvenWithoutContentLength() throws IOException {
        byte[] malformed = {'"', (byte) 0xc3, '"'};
        assertThrows(CharacterCodingException.class, () -> ResultRequest.read(new ByteArrayInputStream(malformed)));
        int limit = 32 * 1024;
        assertTrue(read("[]" + " ".repeat(limit - 2)).isArray());
        var oversized = new ByteArrayInputStream(new byte[limit + 100]);
        assertThrows(IllegalArgumentException.class, () -> ResultRequest.read(oversized));
        assertEquals(99, oversized.available());
    }

    @Test void explicitShareDestinationAndNoForeignOutputs() throws IOException {
        String copy = """
                {"revision":2,"privacyEpoch":0,"purpose":"copy","format":"markdown"}
                """.strip();
        var directed = copy.replace("}", ",\"destinationRef\":\"" + ID + "\"}");
        assertNull(ResultRequest.output(read(copy)).destinationRef());
        assertEquals(UUID.fromString(ID), ResultRequest.output(read(directed.replace("copy", "sharePreview"))).destinationRef());
        for (String invalid : List.of(directed, copy.replace("copy", "sharePreview"), copy.replace("copy", "send"),
                copy.replace("markdown", "html"), directed.replace("copy", "sharePreview").replace(ID, "https://invalid.example"))) {
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.output(read(invalid)));
        }
    }

    @Test void checksOnlyCarryBindingAndEpochs() throws IOException {
        String list = """
                [{"resultId":"%s","messageId":"%s","rev":2,"messageRevision":"%s","privacyEpoch":0,"rightsEpoch":"v2"}]
                """.formatted(ID, ID, "a".repeat(64));
        assertTrue(ResultRequest.checks(read("[]")).isEmpty());
        assertEquals("v2", ResultRequest.checks(read(list)).getFirst().rightsEpoch());
        for (String invalid : List.of("{}", list.replace("rightsEpoch", "access"),
                list.replace("\"v2\"", "2"), list.replace("a".repeat(64), "digest"),
                list.replace("}]", ",\"active\":true}]"))) {
            assertThrows(IllegalArgumentException.class, () -> ResultRequest.checks(read(invalid)));
        }
    }

    @Test void errorResponsesNeverReflectPayloadOrInternalMessages() {
        var controller = new ResultController(null, null);
        for (var status : List.of(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND,
                HttpStatus.CONFLICT, HttpStatus.GONE, HttpStatus.SERVICE_UNAVAILABLE)) {
            var error = controller.failure(new ResponseStatusException(status, "fixture-private-marker"));
            assertEquals(status, error.getStatusCode());
            assertEquals("private, no-store", error.getHeaders().getCacheControl());
            assertEquals("same-origin", error.getHeaders().getFirst("Cross-Origin-Resource-Policy"));
            assertEquals("nosniff", error.getHeaders().getFirst("X-Content-Type-Options"));
            assertFalse(error.getBody().toString().contains("fixture-private-marker"));
        }
        assertEquals(422, controller.failure(new IllegalArgumentException()).getStatusCode().value());
        assertEquals(500, controller.failure(new IllegalStateException()).getStatusCode().value());
    }
}
