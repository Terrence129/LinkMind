package com.linkmind.model;

import com.linkmind.conversation.RuntimeSettings.Capacity;
import com.linkmind.conversation.RuntimeSettings.Context;
import com.linkmind.conversation.RuntimeSettings.ReadLimits;
import java.math.BigDecimal;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class ModelCatalog {
    private static final String OPENAI_RESPONSES = "https://api.openai.com/v1/responses";
    private static final String DEEPSEEK_CHAT = "https://api.deepseek.com/chat/completions";
    private static final Choice CHAT_DEFAULT = new Choice("OpenAI", "gpt-6.1-terra");
    private static final Pattern GPT_6_OR_LATER = Pattern.compile("gpt-(?:[6-9]|[1-9][0-9]+)(?:[.-].+)?");
    private static final Set<String> DEEPSEEK_MODELS = Set.of("deepseek-v4-pro", "deepseek-flash");
    private final Map<Choice, Endpoint> endpoints = new LinkedHashMap<>();
    private final OpenAiModels openAiModels;
    private final boolean officialCatalog;
    private final boolean webSearchConfigured;
    private final boolean replay;
    private final Endpoint openAi;
    private final Endpoint deepSeek;
    private volatile List<String> listedOpenAi = List.of();
    private Instant nextCatalogRefresh = Instant.MIN;

    public ModelCatalog(Environment environment, OpenAiModels openAiModels,
                        @Value("${linkmind.model.openai-key}") String openAiKey,
                        @Value("${linkmind.model.deepseek-key}") String deepSeekKey,
                        @Value("${linkmind.model.idle-seconds}") int idleSeconds,
                        @Value("${linkmind.runtime.max-steps}") int maxSteps,
                        @Value("${linkmind.runtime.turn-timeout-seconds}") int turnSeconds) {
        if (idleSeconds < 1 || idleSeconds > 600) {
            throw new IllegalArgumentException("LINKMIND_STREAM_IDLE_SECONDS must be between 1 and 600");
        }
        if (maxSteps < 1 || maxSteps > 1000 || turnSeconds < 1 || turnSeconds > 7200) {
            throw new IllegalArgumentException("Invalid LINKMIND_MAX_STEPS or LINKMIND_TURN_TIMEOUT_SECONDS");
        }
        if (environment.matchesProfiles("replay") && environment.matchesProfiles("model-integration")) {
            throw new IllegalArgumentException("Select one conversation test profile");
        }
        this.openAiModels = openAiModels;
        webSearchConfigured = !environment.matchesProfiles("replay") && !deepSeekKey.isBlank();
        replay = environment.matchesProfiles("replay");
        officialCatalog = !replay && !environment.matchesProfiles("model-integration");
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
            Protocol protocol = Protocol.valueOf(environment.getRequiredProperty(prefix + "protocol")
                    .strip().replace('-', '_').toUpperCase(Locale.ROOT));
            boolean thinking = environment.getRequiredProperty(prefix + "thinking", Boolean.class);
            Choice choice = new Choice(provider, model);
            List<String> efforts = java.util.Arrays.stream(environment.getProperty(prefix + "reasoning-efforts", "").split(","))
                    .map(String::strip).filter(value -> !value.isEmpty()).distinct().toList();
            List<String> allowed = protocol == Protocol.DEEPSEEK_CHAT ? List.of("none", "low", "high", "max")
                    : protocol == Protocol.OPENAI_RESPONSES ? List.of("none", "low", "medium", "high", "xhigh", "max") : List.of();
            if (!allowed.containsAll(efforts)) throw new IllegalArgumentException("Invalid reasoning efforts in slot " + slot);
            var settings = new Settings(url, idleSeconds, protocol, thinking, maxSteps, turnSeconds)
                    .withReasoningEfforts(efforts);
            String defaultEffort = environment.getProperty(prefix + "default-effort", "").strip();
            if (!defaultEffort.isEmpty()) {
                if (!reasoningEfforts(choice, settings).contains(defaultEffort))
                    throw new IllegalArgumentException("Unsupported default reasoning effort in slot " + slot);
                settings = settings.withReasoningEffort(defaultEffort);
            }
            var endpoint = new Endpoint(settings, environment.getRequiredProperty(prefix + "key"), !loopback);
            if (endpoints.putIfAbsent(choice, endpoint) != null) {
                throw new IllegalArgumentException("Duplicate text model configuration in slot " + slot);
            }
        }
        openAi = new Endpoint(new Settings(OPENAI_RESPONSES, idleSeconds, Protocol.OPENAI_RESPONSES, false, maxSteps, turnSeconds),
                officialCatalog ? resolveKey(openAiKey, "api.openai.com") : "", true);
        deepSeek = new Endpoint(new Settings(DEEPSEEK_CHAT, idleSeconds, Protocol.DEEPSEEK_CHAT, true, maxSteps, turnSeconds),
                officialCatalog ? resolveKey(deepSeekKey, "api.deepseek.com") : "", true);
    }

    private String resolveKey(String primary, String host) {
        if (!primary.isBlank()) {
            return primary;
        }
        return endpoints.values().stream().filter(value -> hasOfficialHost(value, host) && !value.key().isBlank())
                .map(Endpoint::key).findFirst().orElse("");
    }

    public List<AvailableModel> availableModels() {
        refreshOpenAi();
        var available = new LinkedHashMap<Choice, Endpoint>();
        if (!openAi.key().isBlank()) {
            listedOpenAi.forEach(id -> available.put(new Choice("OpenAI", id), openAi));
        }
        if (!deepSeek.key().isBlank()) {
            available.put(new Choice("DeepSeek", "deepseek-v4-pro"), deepSeek);
            available.put(new Choice("DeepSeek", "deepseek-flash"), deepSeek);
        }
        endpoints.forEach((choice, endpoint) -> {
            if (canSelect(choice, endpoint) && (!officialCatalog
                    || (!hasOfficialHost(endpoint, "api.openai.com") && !hasOfficialHost(endpoint, "api.deepseek.com")))) {
                available.putIfAbsent(choice, endpoint);
            }
        });
        // Only promote a model already available to this account. Keep all other entries in order.
        if (available.containsKey(CHAT_DEFAULT)) available.putFirst(CHAT_DEFAULT, available.get(CHAT_DEFAULT));
        return available.entrySet().stream().map(entry -> {
            Choice choice = entry.getKey();
            Settings settings = entry.getValue().settings();
            var efforts = reasoningEfforts(choice, settings);
            String initial = settings.reasoningEffort();
            if (initial == null && CHAT_DEFAULT.equals(choice) && efforts.contains("high")) initial = "high";
            return new AvailableModel(choice.provider(), choice.model(), entry.getValue().cloud(), efforts, initial, null,
                    webSearchConfigured && settings.protocol() != Protocol.COMPATIBLE_TEXT,
                    settings.protocol() != Protocol.COMPATIBLE_TEXT);
        }).toList();
    }

    public Settings settings(Choice choice) {
        Endpoint endpoint = findEndpoint(choice);
        if (endpoint == null || !canSelect(choice, endpoint)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选模型不可用");
        }
        return endpoint.settings();
    }

    public Settings settings(Choice choice, String effort) {
        Settings route = settings(choice);
        if (effort == null) return route;
        if (!reasoningEfforts(choice, route).contains(effort)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选模型不支持这个思考强度");
        }
        return route.withReasoningEffort(effort);
    }

    URI steeringEndpoint(Choice choice, Settings settings) {
        if (settings.protocol() != Protocol.OPENAI_RESPONSES) return null;
        URI url = URI.create(settings.url());
        if (replay && "127.0.0.1".equals(url.getHost()) && "http".equals(url.getScheme())) {
            return URI.create("ws" + settings.url().substring("http".length()));
        }
        return OPENAI_RESPONSES.equals(settings.url()) && "OpenAI".equals(choice.provider()) && eligibleOpenAi(choice.model())
                ? URI.create("wss://api.openai.com/v1/responses") : null;
    }

    public static List<String> reasoningEfforts(Choice choice, Settings route) {
        // A compatible protocol alone does not establish model capabilities.
        if (route.protocol() == Protocol.DEEPSEEK_CHAT && "DeepSeek".equals(choice.provider())
                && DEEPSEEK_MODELS.contains(choice.model()) && DEEPSEEK_CHAT.equals(route.url())) {
            return List.of("none", "low", "high", "max");
        }
        if (!OPENAI_RESPONSES.equals(route.url())) return route.reasoningEfforts();
        return switch (choice.model()) {
            case "gpt-6.2-astra", "gpt-6.2-sol", "gpt-6.1-sol", "gpt-6-astra", "gpt-6-sol" ->
                    List.of("low", "medium", "high", "xhigh", "max");
            case "gpt-6-luna", "gpt-6.1-terra" -> List.of("none", "low", "medium", "high", "xhigh", "max");
            default -> List.of();
        };
    }

    public String keyFor(Choice choice, Settings saved) {
        Endpoint endpoint = findEndpoint(choice);
        if (!matchesRoute(endpoint, saved)) {
            endpoint = endpoints.get(choice);
        }
        // A persisted official selection can outlive the catalogue cache after an application restart.
        if (!matchesRoute(endpoint, saved) && "OpenAI".equals(choice.provider()) && eligibleOpenAi(choice.model())
                && OPENAI_RESPONSES.equals(saved.url()) && !openAi.key().isBlank()) {
            endpoint = openAi;
        }
        if (!matchesRoute(endpoint, saved)) {
            throw new ModelFailure("MODEL_UNAVAILABLE");
        }
        if (endpoint.cloud() && endpoint.key().isBlank()) {
            throw new ModelFailure("MODEL_KEY_MISSING");
        }
        return endpoint.key();
    }

    private static boolean matchesRoute(Endpoint endpoint, Settings saved) {
        return endpoint != null && endpoint.settings().url().equals(saved.url())
                && endpoint.settings().protocol() == saved.protocol();
    }

    private Endpoint findEndpoint(Choice choice) {
        if ("OpenAI".equals(choice.provider()) && listedOpenAi.contains(choice.model()) && !openAi.key().isBlank()) {
            return openAi;
        }
        if ("DeepSeek".equals(choice.provider()) && DEEPSEEK_MODELS.contains(choice.model()) && !deepSeek.key().isBlank()) {
            return deepSeek;
        }
        return endpoints.get(choice);
    }

    private boolean canSelect(Choice choice, Endpoint endpoint) {
        if (!officialCatalog) {
            return true;
        }
        if (hasOfficialHost(endpoint, "api.openai.com")) {
            return eligibleOpenAi(choice.model()) && listedOpenAi.contains(choice.model());
        }
        if (hasOfficialHost(endpoint, "api.deepseek.com")) {
            return DEEPSEEK_MODELS.contains(choice.model());
        }
        return true;
    }

    private static boolean hasOfficialHost(Endpoint endpoint, String host) {
        URI url = URI.create(endpoint.settings().url());
        return "https".equals(url.getScheme()) && host.equalsIgnoreCase(url.getHost())
                && (url.getPort() == -1 || url.getPort() == 443);
    }

    private synchronized void refreshOpenAi() {
        if (openAi.key().isBlank() || Instant.now().isBefore(nextCatalogRefresh)) {
            return;
        }
        var listed = openAiModels.list(openAi.key());
        listed.ifPresent(ids -> listedOpenAi = ids.stream().filter(ModelCatalog::eligibleOpenAi).distinct()
                .sorted(Comparator.comparing((String id) -> id.endsWith("-healthcare"))
                        .thenComparing(Comparator.reverseOrder())).toList());
        nextCatalogRefresh = Instant.now().plus(listed.isPresent() ? Duration.ofMinutes(5) : Duration.ofSeconds(20));
    }

    private static boolean eligibleOpenAi(String model) {
        return model != null && GPT_6_OR_LATER.matcher(model).matches();
    }

    public record Choice(String provider, String model) {
        public boolean vision(Settings settings) {
            return settings.protocol()==Protocol.OPENAI_RESPONSES ||
                    (settings.protocol()==Protocol.DEEPSEEK_CHAT && "deepseek-flash".equals(model));
        }
    }
    public record AvailableModel(String provider, String model, boolean cloud, List<String> reasoningEfforts,
                                 String defaultEffort, String preferredEffort, boolean webSearch, boolean toolCalling) {
        public AvailableModel prefer(String effort) {
            return new AvailableModel(provider, model, cloud, reasoningEfforts, defaultEffort,
                    effort != null && reasoningEfforts.contains(effort) ? effort : null, webSearch, toolCalling);
        }
    }

    public enum Protocol { COMPATIBLE_TEXT, OPENAI_RESPONSES, DEEPSEEK_CHAT }

    public record Settings(String url, int idleSeconds, Protocol protocol, Boolean thinking, Integer maxSteps, Integer turnSeconds,
                           Integer toolParallelism, BigDecimal costUsd, Context context, Capacity capacity, String reasoningEffort,
                           List<String> reasoningEfforts, ReadLimits readLimits) {
        public Settings(String url, int idleSeconds, Protocol protocol, boolean thinking, int maxSteps, int turnSeconds) {
            this(url, idleSeconds, protocol, thinking, maxSteps, turnSeconds, 10, BigDecimal.ZERO, null, null, null, List.of(), null);
        }

        public Settings withReasoningEffort(String effort) {
            return new Settings(url, idleSeconds, protocol, effort == null ? thinking : !"none".equals(effort),
                    maxSteps, turnSeconds, toolParallelism, costUsd, context, capacity, effort, reasoningEfforts, readLimits);
        }

        Settings withReasoningEfforts(List<String> efforts) {
            return new Settings(url, idleSeconds, protocol, thinking, maxSteps, turnSeconds,
                    toolParallelism, costUsd, context, capacity, reasoningEffort, efforts, readLimits);
        }

        public Settings forSummary() {
            return new Settings(url, idleSeconds, protocol, false, maxSteps, turnSeconds,
                    toolParallelism, costUsd, context, capacity, null, reasoningEfforts, readLimits);
        }

        public Settings forBoundedReview(Choice choice) {
            var supported=ModelCatalog.reasoningEfforts(choice,this);
            for (String effort : List.of("none","minimal","low")) {
                if (supported.contains(effort)) return forSummary().withReasoningEffort(effort);
            }
            return forSummary();
        }

        public Settings {
            // V1 turns stored only the endpoint and the idle timeout.
            if (toolParallelism == null || toolParallelism == 0) toolParallelism = 10;
            if (costUsd == null) costUsd = BigDecimal.ZERO;
            if (thinking == null) thinking = false;
            if (reasoningEfforts == null) reasoningEfforts = List.of();
            if (protocol == null) {
                protocol = Protocol.COMPATIBLE_TEXT;
            }
            if (maxSteps == null || maxSteps == 0) {
                maxSteps = 1000;
            }
            if (turnSeconds == null || turnSeconds == 0) {
                turnSeconds = 1800;
            }
        }
    }

    private record Endpoint(Settings settings, String key, boolean cloud) {}
}
