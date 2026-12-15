package com.linkmind.connector.oauth;

import com.linkmind.connector.oauth.ConnectorOAuthDiscovery.Server;
import com.linkmind.connector.oauth.ConnectorOAuthMapper.Stored;
import com.linkmind.connector.protocol.ConnectorHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** OAuth code + PKCE. Each attempt is bound to the owner, draft reference, resource, issuer and redirect. */
@Component
public class ConnectorOAuth {
    public static final class AuthorizationLost extends IllegalArgumentException {
        private AuthorizationLost() {
            super("应用授权已过期或已撤销，请到「设置 → 应用连接」选择对应账号并重新认证");
        }
    }

    public static final class TokenFailure extends IllegalArgumentException {
        private TokenFailure(String message) { super(message); }
    }

    private record Pending(Server server, String redirect, String verifier) {
        @Override public String toString() { return "Pending[redacted]"; }
    }
    private record Tokens(Server server, String access, String refresh, long expires) {
        @Override public String toString() { return "Tokens[redacted]"; }
    }
    private record Key(String owner, String reference) {}

    private final ConnectorOAuthDiscovery discovery;
    private final ConnectorHttp http;
    private final ConnectorVault vault;
    private final ConnectorOAuthMapper store;
    private final ObjectMapper json;
    private final String redirect;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<Key, CompletableFuture<Boolean>> refreshing = new ConcurrentHashMap<>();

    public ConnectorOAuth(ConnectorOAuthDiscovery discovery, ConnectorHttp http, ConnectorVault vault,
                          ConnectorOAuthMapper store, ObjectMapper json,
                          @Value("${linkmind.web.origin}") String origin) {
        this.discovery = discovery;
        this.http = http;
        this.vault = vault;
        this.store = store;
        this.json = json;
        redirect = origin.replaceFirst("/$", "") + "/api/connectors/oauth/callback";
    }

    /** Only fixed local diagnostics may cross the HTTP boundary. */
    public static final class SetupFailure extends IllegalArgumentException {
        SetupFailure(String message) { super(message); }
    }

    public Set<String> missingClients(Set<String> required) {
        return discovery.missingClients(required);
    }

    public String start(String owner, String endpoint, String returnId) {
        Server server;
        try {
            server = discovery.discover(endpoint, redirect);
        } catch (SetupFailure known) {
            throw known;
        } catch (ConnectorHttp.InterruptedRequest unavailable) {
            throw new SetupFailure("无法访问 OAuth 服务，请检查网络和服务地址后重试");
        } catch (RuntimeException invalid) {
            throw new SetupFailure("无法确认 OAuth 服务信息，请检查服务地址和认证方式");
        }
        String state = nonce();
        String verifier = nonce();
        String secret = vault.seal(context(owner, returnId, 0), json.writeValueAsString(new Pending(server, redirect, verifier)));
        store.cleanup();
        if (store.pending(owner,returnId,digest(state),secret)!=1)
            throw new IllegalArgumentException("这次授权已经开始，请勿重复提交");
        var query = new HashMap<>(Map.of("response_type","code", "client_id",server.client().clientId(),
                "redirect_uri",redirect, "state",state, "code_challenge",digest(verifier),
                "code_challenge_method","S256", "resource",server.endpoint()));
        query.putAll(discovery.authorizationOptions(server));
        if (!server.scope().isBlank()) query.put("scope",server.scope());
        return server.authorize() + "?" + form(query);
    }

    public String finish(String owner, String state, String code) {
        return finish(owner, state, code, null);
    }

    public String finish(String owner, String state, String code, String issuer) {
        if (state == null || state.length()!=43) throw invalidAttempt();
        var row = store.claim(owner, digest(state)).orElseThrow(ConnectorOAuth::invalidAttempt);
        var attempt = decrypt(owner,row,Pending.class);
        var server = attempt.server();
        if ((issuer != null || server.requireIssuer()) && !server.issuer().equals(issuer)
                || !attempt.redirect().equals(redirect)) throw invalidAttempt();
        if (code == null || code.isBlank() || code.length()>8192)
            throw new IllegalArgumentException("未完成授权，请重新连接");
        request(owner, row, server, Map.of("grant_type","authorization_code", "redirect_uri",redirect,
                "code",code, "code_verifier",attempt.verifier()), "");
        return row.reference();
    }

    // No network or refresh on a settings or directory lookup.
    public String warning(String owner, String reference) {
        var row=store.active(owner,reference).orElseThrow(ConnectorOAuth::expired);
        var token=decrypt(owner,row,Tokens.class);
        if (!token.refresh().isBlank() || token.expires()==Long.MAX_VALUE) return null;
        if (token.expires()<=now()) throw expired();
        return "本次授权未提供续期凭据，到期后将无法访问。请重新认证并允许离线访问（如服务支持）";
    }

    public String token(String owner, String returnId) {
        var row = store.active(owner,returnId).orElseThrow(ConnectorOAuth::expired);
        var token = decrypt(owner,row,Tokens.class);
        if (token.expires() > now()+30) return token.access();
        if (token.refresh().isBlank()) {
            if (token.expires()>now()) return token.access();
            throw expired();
        }
        var key = new Key(owner,returnId);
        // Only one caller can rotate this connection's refresh token at a time in the local backend.
        // No token values are cached between requests and no database lock spans the network.
        var attempt = new CompletableFuture<Boolean>();
        var ongoing = refreshing.putIfAbsent(key,attempt);
        if (ongoing!=null) {
            try {
                if (!ongoing.join()) throw expired();
            } catch (java.util.concurrent.CompletionException failed) {
                if (failed.getCause() instanceof RuntimeException cause) throw cause;
                throw failed;
            }
            return decrypt(owner,store.active(owner,returnId).orElseThrow(ConnectorOAuth::expired),Tokens.class).access();
        }
        try {
            var current = store.active(owner,returnId).orElseThrow(ConnectorOAuth::expired);
            var access = row.version()!=current.version() ? decrypt(owner,current,Tokens.class).access()
                    : request(owner,row,token.server(), Map.of("grant_type","refresh_token",
                        "refresh_token",token.refresh()), token.refresh());
            attempt.complete(true);
            return access;
        } catch (RuntimeException failure) {
            attempt.completeExceptionally(failure);
            throw failure;
        } finally {
            attempt.complete(false);
            refreshing.remove(key,attempt);
        }
    }

    /** Discard local credentials even if a late browser redirect or refresh is still in flight. */
    public void revoke(String owner, String returnId) {
        store.revoke(owner,returnId);
    }

    private String request(String owner, Stored row, Server server, Map<String,String> fields, String previous) {
        var headers = new HashMap<>(Map.of("Content-Type","application/x-www-form-urlencoded",
                "Accept","application/json"));
        var form = new HashMap<>(fields);
        form.put("resource",server.endpoint());
        var client = server.client();
        if ("client_secret_basic".equals(client.method())) {
            String credentials = encode(client.clientId()) + ":" + encode(client.clientSecret());
            headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(UTF_8)));
        } else {
            form.put("client_id",client.clientId());
            if ("client_secret_post".equals(client.method())) form.put("client_secret",client.clientSecret());
        }
        JsonNode body;
        int status;
        try {
            var response = http.send("POST",server.token(),headers,form(form));
            status=response.status();
            body=json.readTree(response.body());
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        if (body==null || !body.isObject()) throw unavailable();
        if (status!=200) {
            if (status==400 || status==401) {
                switch (body.path("error").asString("")) {
                    case "invalid_grant" -> throw expired();
                    case "invalid_client", "unauthorized_client", "invalid_scope", "invalid_request" ->
                        throw new TokenFailure("授权服务拒绝请求，请核对 OAuth 客户端配置和授权范围");
                }
            }
            throw unavailable();
        }
        var access = body.path("access_token").asString("");
        var refresh = body.path("refresh_token").asString("");
        if (refresh.isBlank()) refresh=previous;
        long lifetime = body.path("expires_in").asLong(-1L);
        if (!"Bearer".equalsIgnoreCase(body.path("token_type").asString("")) || access.isBlank()
                || access.length()>16000 || refresh.length()>65536 || access.chars().anyMatch(c -> c<33 || c>=127)
                || body.has("expires_in") && (lifetime<1 || lifetime>Integer.MAX_VALUE)) throw unavailable();
        var next = new Tokens(server,access,refresh,lifetime<0 ? Long.MAX_VALUE : now()+lifetime);
        String cipher = vault.seal(context(owner,row.reference(),row.version()+1), json.writeValueAsString(next));
        if (store.save(owner,row.reference(),row.version(),cipher)!=1) throw expired();
        return access;
    }

    private <T> T decrypt(String owner, Stored row, Class<T> type) {
        try {
            return json.readValue(vault.open(context(owner,row.reference(),row.version()),row.sealed()),type);
        } catch (RuntimeException unreadable) {
            throw expired();
        }
    }

    private static String context(String owner, String ref, long version) {
        return "oauth:" + owner.length() + ":" + owner + ":" + ref + ":" + version;
    }

    long now() { return Instant.now().getEpochSecond(); }

    private String nonce() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String digest(String value) {
        try {
            var result = MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(result);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String encode(String value) { return URLEncoder.encode(value,UTF_8); }
    private static String form(Map<String,String> values) {
        return values.entrySet().stream().map(e -> e.getKey()+"="+encode(e.getValue())).collect(Collectors.joining("&"));
    }

    private static IllegalArgumentException invalidAttempt() {
        return new IllegalArgumentException("本次授权请求已失效或不匹配，请重新发起认证");
    }

    private static TokenFailure unavailable() {
        return new TokenFailure("授权服务暂时不可用或响应异常，本次未执行，请稍后重试");
    }

    private static AuthorizationLost expired() {
        return new AuthorizationLost();
    }
}
