package com.linkmind.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
final class OpenAiModels {
    private static final Logger log = LoggerFactory.getLogger(OpenAiModels.class);
    private final ObjectMapper json;

    OpenAiModels(ObjectMapper json) {
        this.json = json;
    }

    Optional<List<String>> list(String key) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create("https://api.openai.com/v1/models").toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3500);
            connection.setReadTimeout(3500);
            connection.setRequestProperty("Authorization", "Bearer " + key);
            int status = connection.getResponseCode();
            if (status != 200) {
                log.warn("OpenAI model catalogue returned HTTP {}", status);
                return Optional.empty();
            }
            try (var input = connection.getInputStream()) {
                var root = json.readTree(input);
                if (root == null || !root.path("data").isArray()) {
                    return Optional.empty();
                }
                var ids = new ArrayList<String>();
                root.path("data").forEach(item -> {
                    if (item.path("id").isString()) {
                        ids.add(item.path("id").asString());
                    }
                });
                return Optional.of(ids);
            }
        } catch (IOException | tools.jackson.core.JacksonException failure) {
            log.warn("OpenAI model catalogue could not be read ({})", failure.getClass().getSimpleName());
            return Optional.empty();
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
