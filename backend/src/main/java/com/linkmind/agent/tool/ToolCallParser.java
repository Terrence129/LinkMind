package com.linkmind.agent.tool;

import com.linkmind.conversation.turn.Turn.Proposal;
import com.linkmind.model.ModelClient.Call;
import com.linkmind.model.ModelFailure;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

@Component
public record ToolCallParser(ObjectMapper json) {
    public ParsedCall parse(Call call) {
        JsonNode arguments;
        try {
            arguments = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(call.arguments());
        } catch (JacksonException failure) {
            arguments = json.nullNode();
        }
        if (arguments == null) {
            arguments = json.nullNode();
        }
        if (call.id().indexOf(0) >= 0 || call.name().indexOf(0) >= 0
                || call.id().length() > 256 || call.name().length() > 128) {
            throw new ModelFailure("INVALID_STREAM");
        }
        String fingerprint = arguments.isObject()
                ? json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(json.convertValue(arguments, Object.class))
                : call.arguments();
        return new ParsedCall(new Proposal(call.id(), call.name(), sha256(fingerprint)), arguments);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public record ParsedCall(Proposal proposal, JsonNode raw) {}

}
