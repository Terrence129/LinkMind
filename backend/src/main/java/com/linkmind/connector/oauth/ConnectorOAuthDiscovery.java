package com.linkmind.connector.oauth;

import com.linkmind.connector.protocol.ConnectorHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import com.linkmind.connector.oauth.ConnectorOAuth.SetupFailure;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

/** Bind OAuth discovery to an exact local registration or the advertised protected resource. */
@Component
class ConnectorOAuthDiscovery {
    // Consume only parameters of the leading Bearer challenge. A second scheme starts a new challenge.
    private static final Pattern PARAMETER = Pattern.compile(
            "\\G\\s*([A-Za-z0-9_-]+)\\s*=\\s*(?:\"([^\"\\\\]*)\"|([^,\\s\"]+))\\s*(?:,|$)");

    record Client(String clientId, String clientSecret, String method) {
        @Override public String toString() { return "Client[redacted]"; }
    }
    record Server(String endpoint, String issuer, String authorize, String token, boolean requireIssuer,
                  String scope, Client client) {}

    private final ConnectorHttp http;
    private final ObjectMapper json;
    private final String config;

    ConnectorOAuthDiscovery(ConnectorHttp http, ObjectMapper json,
                            @Value("${LINKMIND_CONNECTOR_OAUTH_CLIENTS:}") String config) {
        this.http = http;
        this.json = json;
        this.config = config;
    }

    private Map<String,Map<String,String>> options=Map.of();

    // Only trusted local configuration may supply extra front-channel parameters.
    @Value("${linkmind.connectors.authorization-options:[]}")
    void configureOptions(String config) {
        var rules=json.readTree(config);
        if (!rules.isArray()) throw invalid();
        var result=new java.util.HashMap<String,Map<String,String>>();
        for (var rule:rules) {
            var issuer=rule.path("issuer").asString("");
            var params=rule.path("parameters");
            if (issuer.isBlank() || !params.isObject()) throw invalid();
            var values=new java.util.HashMap<String,String>();
            for (var key:params.propertyNames()) {
                var value=params.path(key);
                if (!List.of("access_type","prompt").contains(key) || !value.isString()
                        || value.asString().isBlank() || value.asString().length()>128) throw invalid();
                values.put(key,value.asString());
            }
            if (result.put(issuer,Map.copyOf(values))!=null) throw invalid();
        }
        options=Map.copyOf(result);
    }

    Map<String,String> authorizationOptions(Server server) {
        return options.getOrDefault(server.issuer(),Map.of());
    }

    Server discover(String endpoint, String redirect) {
        URI uri = http.endpoint(endpoint);
        var preset = configured().get(endpoint);
        String challenge = "";
        String resourceScopes = "";
        String issuer;
        JsonNode server;
        if (preset != null && "oidc".equals(preset.path("discovery").asString(""))) {
            // Only local configuration can pin an issuer for this exact endpoint. Never accept it from a tool.
            issuer = preset.path("issuer").asString("");
            URI pinned = http.endpoint(issuer);
            if (!preset.hasNonNull("scope")) throw invalid();
            server = metadata(List.of(pinned.toString().replaceFirst("/$", "") + "/.well-known/openid-configuration"));
        } else {
            var probe = http.send("GET", endpoint, Map.of("Accept","application/json"), null);
            challenge = probe.status()==401 ? probe.headers().getOrDefault("www-authenticate","").strip() : "";
            challenge = challenge.regionMatches(true,0,"Bearer ",0,7) ? challenge.substring(7) : "";
            var resource = resourceMetadata(uri, challenge);
            resourceScopes = scopes(resource.path("scopes_supported"));
            issuer = resource.path("authorization_servers").path(0).asString("");
            if (issuer.isBlank()) throw invalid();
            if (preset!=null && !issuer.equals(preset.path("issuer").asString("")))
                throw new SetupFailure("OAuth 客户端配置的签发方与服务声明不一致，请核对 issuer");
            server = serverMetadata(http.endpoint(issuer));
        }
        if (!issuer.equals(server.path("issuer").asString(""))) throw invalid();
        var methods = server.path("code_challenge_methods_supported");
        if (!methods.isArray() || StreamSupport.stream(methods.spliterator(), false)
                .noneMatch(m -> "S256".equals(m.asString(""))))
            throw new SetupFailure("服务未声明支持 PKCE S256，请改用服务提供的访问令牌");
        String authorize = http.endpoint(server.path("authorization_endpoint").asString("")).toString();
        String token = http.endpoint(server.path("token_endpoint").asString("")).toString();
        // Only the protected resource describes this app. Issuer-wide scopes can cover unrelated services.
        var scope = preset != null && preset.hasNonNull("scope") ? preset.path("scope").asString("")
                : resourceScopes.isEmpty() ? capture("scope", challenge) : resourceScopes;
        if (scope.length() > 2048 || scope.chars().anyMatch(c -> c<32 || c>=127 || c=='"' || c=='\\')) throw invalid();
        var client = preset == null ? register(server, redirect) : client(preset);
        return new Server(endpoint, issuer, authorize, token,
                server.path("authorization_response_iss_parameter_supported").asBoolean(false), scope,client);
    }

    private static String scopes(JsonNode advertised) {
        if (advertised.isMissingNode() || advertised.isNull()) return "";
        if (!advertised.isArray()) throw invalid();
        var names = new LinkedHashSet<String>();
        for (var value : advertised) {
            var name = value.asString("");
            if (!value.isString() || name.isEmpty() || name.chars().anyMatch(c -> c<=32 || c>=127 || c=='"' || c=='\\'))
                throw invalid();
            names.add(name);
        }
        return String.join(" ", names);
    }

    private static String capture(String key, String challenge) {
        var field = PARAMETER.matcher(challenge);
        while (field.find()) {
            if (key.equalsIgnoreCase(field.group(1))) return field.group(2)==null ? field.group(3) : field.group(2);
        }
        return "";
    }

    private JsonNode resourceMetadata(URI endpoint, String challenge) {
        String root = endpoint.resolve("/.well-known/oauth-protected-resource").toString();
        String hint = capture("resource_metadata",challenge);
        var candidates = new LinkedHashSet<String>();
        if (!hint.isBlank()) candidates.add(http.endpoint(hint).toString());
        candidates.add(root + endpoint.getRawPath());
        candidates.add(root);
        var resource = metadata(candidates);
        var advertised = http.endpoint(resource.path("resource").asString(""));
        // A shared server may publish a parent resource. Never accept a sibling path or another origin.
        String path = advertised.getRawPath().replaceFirst("/$", "");
        if (!endpoint.resolve("/").equals(advertised.resolve("/")) ||
                !endpoint.getRawPath().equals(path) && !endpoint.getRawPath().startsWith(path + "/"))
            throw invalid();
        return resource;
    }

    private JsonNode serverMetadata(URI issuer) {
        String base = issuer.resolve("/").toString();
        String path = issuer.getRawPath().replaceFirst("/$", "");
        var candidates = new LinkedHashSet<String>();
        candidates.add(base + ".well-known/oauth-authorization-server" + path);
        candidates.add(base + ".well-known/openid-configuration" + path);
        candidates.add(issuer.toString().replaceFirst("/$", "") + "/.well-known/openid-configuration");
        return metadata(candidates);
    }

    private JsonNode metadata(Iterable<String> urls) {
        for (String url : urls) {
            var response = http.send("GET", url, Map.of("Accept","application/json"), null);
            if (response.status() == 200) {
                var result = parse(response.body());
                if (result.isObject()) return result;
            }
        }
        throw invalid();
    }

    private Map<String,JsonNode> configured() {
        if (config.isBlank()) return Map.of();
        try (var input = Files.newInputStream(Path.of(config))) {
            var clients = json.readTree(input);
            if (!clients.isArray()) throw invalid();
            var result = new java.util.HashMap<String,JsonNode>();
            for (var entry : clients) {
                String endpoint = entry.path("endpoint").asString("");
                if (endpoint.isBlank() || result.put(endpoint,entry)!=null) throw invalid();
            }
            return result;
        } catch (IOException | RuntimeException e) {
            throw new SetupFailure("无法读取 OAuth 客户端配置，请检查文件路径、JSON 格式和重复的服务地址");
        }
    }

    Set<String> missingClients(Set<String> required) {
        var missing = new LinkedHashSet<>(required);
        try {
            var clients = configured();
            missing.removeIf(endpoint -> {
                var entry = clients.get(endpoint);
                if (entry == null || entry.path("issuer").asString("").isBlank()) return false;
                try {
                    client(entry);
                    return true;
                } catch (SetupFailure invalid) {
                    return false;
                }
            });
        } catch (SetupFailure unreadable) {
            return required;
        }
        return missing;
    }

    private Client register(JsonNode server, String redirect) {
        String registration = server.path("registration_endpoint").asString("");
        if (registration.isBlank())
            throw new SetupFailure("服务不提供动态注册，请先在 LinkMind 后端配置 OAuth 客户端。若服务支持，也可选择「使用 Bearer 令牌」");
        String body = json.writeValueAsString(Map.of("client_name","LinkMind", "redirect_uris",List.of(redirect),
                "response_types",List.of("code"), "token_endpoint_auth_method","none",
                "grant_types",List.of("authorization_code","refresh_token")));
        var response = http.send("POST", http.endpoint(registration).toString(),
                Map.of("Content-Type","application/json", "Accept","application/json"), body);
        if (response.status()!=201 && response.status()!=200)
            throw new SetupFailure("OAuth 动态注册未完成，请核对回调地址或预配置客户端");
        var result = parse(response.body());
        var id = result.path("client_id").asString("");
        if (id.isBlank() || id.length()>1024 || !"none".equals(result.path("token_endpoint_auth_method").asString("none")))
            throw invalid();
        return new Client(id, "", "none");
    }

    private static Client client(JsonNode preset) {
        String id = preset.path("clientId").asString("");
        String secret = preset.path("clientSecret").asString("");
        String method = preset.path("method").asString(secret.isBlank() ? "none" : "client_secret_basic");
        if (id.isBlank() || id.length() > 1024 || !List.of("none","client_secret_post","client_secret_basic").contains(method)
                || "none".equals(method)!=secret.isBlank())
            throw new SetupFailure("请核对 OAuth 客户端 ID、密钥和认证方式");
        return new Client(id,secret,method);
    }

    private JsonNode parse(String body) {
        try {
            return json.readTree(body);
        } catch (RuntimeException ignored) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new SetupFailure("无法确认 OAuth 服务地址、签发方或认证能力，请核对连接信息");
    }
}
