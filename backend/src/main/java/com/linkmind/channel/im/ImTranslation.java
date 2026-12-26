package com.linkmind.channel.im;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** On demand only. The local LibreTranslate service receives one visible text, with no account metadata. */
@RestController
@RequestMapping("/api/im/translation")
final class ImTranslation {
    private static final Set<String> TARGETS = Set.of("zh", "en", "ja", "es", "fr", "de", "ko");
    private final AccountAccess access;
    private final ImMessageMapper messages;
    private final ObjectMapper json;
    private final URI endpoint;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    ImTranslation(AccountAccess access, ImMessageMapper messages, ObjectMapper json,
                  @Value("${linkmind.im.translation-port:0}") int port) {
        this.access = access;
        this.messages = messages;
        this.json = json;
        endpoint = port > 0 && port <= 65535 ? URI.create("http://127.0.0.1:" + port + "/translate") : null;
    }

    record Translate(UUID messageId, String target) {}

    @GetMapping
    Map<String, Boolean> available() {
        return Map.of("available", endpoint != null);
    }

    @PostMapping
    Map<String, String> translate(HttpServletRequest request, @RequestBody Translate input) {
        String owner = access.requireWorkspace(request);
        if (endpoint == null) throw unavailable();
        if (input.messageId == null || input.target == null || !TARGETS.contains(input.target))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择消息与翻译语言");
        String text = source(owner, input.messageId);
        var body = Map.of("source", "auto", "target", input.target, "format", "text", "q", text);
        var query = HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
        String translated;
        try {
            var response = client.send(query, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200 || response.body().length > 256 * 1024) throw unavailable();
            translated = json.readTree(response.body()).path("translatedText").asString("");
            if (translated.isBlank()) throw unavailable();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | tools.jackson.core.JacksonException failure) {
            throw unavailable();
        }
        if (!source(owner, input.messageId).equals(text))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "原消息已变化");
        return Map.of("text", translated);
    }

    private String source(String owner, UUID id) {
        var rows = messages.byIds(owner, id.toString());
        if (rows.isEmpty() || rows.getFirst().recalledAt() != null)
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "消息已失效或不可见");
        var text = json.readTree(rows.getFirst().body()).path("text").asString("");
        if (text.isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息没有可翻译的文本");
        return text;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "本机翻译服务不可用");
    }
}
