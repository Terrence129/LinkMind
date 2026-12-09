package com.linkmind.model;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
public class ModelCatalog {
    private final Map<Choice, Endpoint> endpoints = new LinkedHashMap<>();

    public ModelCatalog(Environment environment, @Value("${linkmind.model.idle-seconds}") int idleSeconds) {
        if (idleSeconds < 1 || idleSeconds > 600) {
            throw new IllegalArgumentException("LINKMIND_STREAM_IDLE_SECONDS must be between 1 and 600");
        }
        for (String slot : List.of("primary", "secondary")) {
            String prefix = "linkmind.model." + slot + ".";
            String url = environment.getRequiredProperty(prefix + "url");
            String provider = environment.getRequiredProperty(prefix + "provider").strip();
            String model = environment.getRequiredProperty(prefix + "id").strip();
            if (url.isBlank() && provider.isBlank() && model.isBlank()) {
                continue;
            }

            URI uri = URI.create(url);
            boolean loopback = "127.0.0.1".equals(uri.getHost());
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || !Set.of("https", "http").contains(uri.getScheme())
                    || ("http".equals(uri.getScheme()) && !loopback) || provider.isBlank() || model.isBlank()) {
                throw new IllegalArgumentException("Invalid text model configuration in slot " + slot);
            }
            if (environment.matchesProfiles("replay") && !loopback) {
                throw new IllegalArgumentException("Replay model endpoints must be on 127.0.0.1");
            }
            Choice choice = new Choice(provider, model);
            var endpoint = new Endpoint(new Settings(url, idleSeconds), environment.getRequiredProperty(prefix + "key"));
            if (endpoints.putIfAbsent(choice, endpoint) != null) {
                throw new IllegalArgumentException("Duplicate text model configuration in slot " + slot);
            }
        }
    }

    public List<Choice> choices() {
        return List.copyOf(endpoints.keySet());
    }

    public Settings settings(Choice choice) {
        Endpoint endpoint = endpoints.get(choice);
        if (endpoint == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选模型不可用");
        }
        return endpoint.settings();
    }

    public String keyFor(Choice choice, Settings saved) {
        Endpoint endpoint = endpoints.get(choice);
        if (endpoint == null || !endpoint.settings().url().equals(saved.url())) {
            throw new ModelFailure("MODEL_UNAVAILABLE");
        }
        return endpoint.key();
    }

    public record Choice(String provider, String model) {}

    public record Settings(String url, int idleSeconds) {}

    private record Endpoint(Settings settings, String key) {}
}
