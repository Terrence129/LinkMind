package com.linkmind.connector.oauth;

import com.linkmind.connector.protocol.ConnectorHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorOAuthTest {
    private static final String URL = "https://tools.example/mcp";
    private static final String ISSUER = "https://login.example/users";
    private static final String ORIGIN = "http://127.0.0.1:5173";
    private static final String REDIRECT = ORIGIN + "/api/connectors/oauth/callback";
    private static final String REF = "7c6577f4:unique-attempt";
    private final ObjectMapper json = new ObjectMapper();
    private final Provider http = new Provider();
    private final Store store = new Store();

    @AfterEach void close() throws IOException { http.close(); }

    private static Map<String,String> fields(String text) {
        var map = new HashMap<String,String>();
        for (String entry : text.split("&")) {
            String[] pair=entry.split("=",2);
            map.put(pair[0],URLDecoder.decode(pair[1],UTF_8));
        }
        return map;
    }

    private long now=1000;
    private String options="[]";

    private ConnectorOAuth client(String config) {
        var discovery = new ConnectorOAuthDiscovery(http,json,config);
        discovery.configureOptions(options);
        return new ConnectorOAuth(discovery,http,new ConnectorVault(Base64.getEncoder().encodeToString(new byte[32]),"unused"),store,json,ORIGIN) {
            @Override long now() { return now; }
        };
    }

    private static final class Provider extends ConnectorHttp {
        Response override;
        boolean mismatchedIssuer;
        boolean pkce=true;
        boolean registration=true;
        int registrations;
        int exchanges;
        String verifier;
        Runnable afterSend;
        String authorization;
        String scopes = "tasks.read\",\"tasks.write";
        String challenge = "Bearer resource_metadata=\"https://tools.example/meta\", scope=\"tasks.read\"";

        Provider() { super(""); }

        @Override public Response send(String method, String url, Map<String,String> headers, String body) {
            switch (url) {
                case URL:
                    return new Response(401, Map.of("www-authenticate",challenge),"");
                case "https://tools.example/.well-known/oauth-protected-resource/mcp":
                case "https://tools.example/meta":
                    return ok("""
                            {"resource":"https://tools.example/mcp","authorization_servers":["https://login.example/users"],
                             "scopes_supported":["%s"]}
                            """.formatted(scopes));
                case "https://login.example/users/.well-known/openid-configuration":
                case "https://login.example/.well-known/oauth-authorization-server/users":
                    return ok("""
                            {"issuer":"%s","authorization_endpoint":"https://login.example/authorize",
                             %s"token_endpoint":"https://login.example/token",
                             "code_challenge_methods_supported":["%s"],"authorization_response_iss_parameter_supported":true}
                            """.formatted(mismatchedIssuer ? ISSUER+"/" : ISSUER,
                                    registration ? "\"registration_endpoint\":\"https://login.example/register\"," : "", pkce ? "S256" : "plain"));
                case "https://login.example/register":
                    assertEquals("POST",method);
                    registrations++;
                    assertTrue(body.contains(REDIRECT));
                    return ok("{\"client_id\":\"test-client\"}");
                case "https://login.example/token":
                    assertEquals("POST",method);
                    authorization=headers.get("Authorization");
                    var form=fields(body);
                    assertEquals(URL,form.get("resource"));
                    exchanges++;
                    if (override!=null) return override;
                    if (afterSend!=null) afterSend.run();
                    if ("authorization_code".equals(form.get("grant_type"))) {
                        assertEquals("code+with spaces",form.get("code"));
                        assertEquals(REDIRECT,form.get("redirect_uri"));
                        verifier=form.get("code_verifier");
                        return ok("""
                                {"token_type":"Bearer","access_token":"short-grant","expires_in":8,"refresh_token":"refresh-1"}
                                """);
                    }
                    assertEquals("refresh_token",form.get("grant_type"));
                    assertEquals("refresh-1",form.get("refresh_token"));
                    return ok("""
                            {"token_type":"bearer","access_token":"next-grant","expires_in":3600,"refresh_token":"refresh-2"}
                            """);
                default: throw new AssertionError("unexpected outbound call");
            }
        }

        private static Response ok(String body) { return new Response(200,Map.of(),body); }
    }

    private static final class Store implements ConnectorOAuthMapper {
        String pending;
        String owner;
        volatile Stored record;
        Runnable onRead;

        @Override public void cleanup() {}
        @Override public int pending(String user,String ref,String hash,String sealed) {
            if (record!=null) return 0;
            owner=user;
            pending=hash;
            record=new Stored(ref,sealed,0);
            return 1;
        }
        @Override public Optional<Stored> claim(String user,String hash) {
            if (!user.equals(owner)||!hash.equals(pending)) return Optional.empty();
            pending=null;
            return Optional.of(record);
        }
        @Override public Optional<Stored> active(String user,String ref) {
            if (record==null||!record.reference().equals(ref)||!owner.equals(user)||record.version()<1) return Optional.empty();
            if (onRead!=null) onRead.run();
            return Optional.of(record);
        }
        @Override public int save(String user,String ref,long version,String sealed) {
            if (record==null||!record.reference().equals(ref)||!owner.equals(user)||record.version()!=version) return 0;
            record=new Stored(ref,sealed,version+1);
            return 1;
        }
        @Override public void revoke(String user,String ref) {
            if (user.equals(owner)&&record.reference().equals(ref)) { record=null; pending=null; }
        }
    }

    @Test void pkceOwnerBoundSingleUseAndRefresh() throws Exception {
        var oauth=client("");
        var query=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery());
        String state=query.get("state");
        assertEquals("tasks.read tasks.write",query.get("scope"));
        assertEquals(URL,query.get("resource"));
        assertEquals(REDIRECT,query.get("redirect_uri"));
        assertEquals("S256",query.get("code_challenge_method"));
        assertNotEquals(state,store.pending);
        assertThrows(IllegalArgumentException.class,()->oauth.finish("b",state,"code+with spaces",ISSUER));
        assertEquals(REF,oauth.finish("a",state,"code+with spaces",ISSUER));
        assertThrows(IllegalArgumentException.class,()->oauth.finish("a",state,"code+with spaces",ISSUER));
        assertEquals(1,http.exchanges);
        assertFalse(store.record.sealed().contains("short-grant"));
        assertFalse(store.record.sealed().contains("refresh-1"));
        var hash=MessageDigest.getInstance("SHA-256").digest(http.verifier.getBytes(UTF_8));
        assertEquals(query.get("code_challenge"),Base64.getUrlEncoder().withoutPadding().encodeToString(hash));
        assertThrows(IllegalArgumentException.class,()->oauth.token("b",REF));
        assertEquals("next-grant",oauth.token("a",REF));
        assertEquals("next-grant",oauth.token("a",REF));
        assertEquals(2,http.exchanges);
        oauth.revoke("a",REF);
        assertThrows(IllegalArgumentException.class,()->oauth.token("a",REF));
    }

    private ConnectorOAuth connected() {
        var oauth=client("");
        var query=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery());
        oauth.finish("a",query.get("state"),"code+with spaces",ISSUER);
        return oauth;
    }

    @Test void consentOptionsAreIssuerScopedAndCannotOverridePkce() {
        options="""
                [{"issuer":"https://login.example/users","parameters":{"access_type":"offline","prompt":"consent"}}]
                """;
        var query=fields(URI.create(client("").start("a",URL,REF)).getRawQuery());
        assertEquals("offline",query.get("access_type"));
        assertEquals("consent",query.get("prompt"));
        assertEquals("tasks.read tasks.write",query.get("scope"));
        store.revoke("a",REF);
        options=options.replace(ISSUER,ISSUER+"/other");
        assertFalse(client("").start("b",URL,"other").contains("access_type"));
        options=options.replace("prompt","code_challenge");
        assertThrows(IllegalArgumentException.class,()->client(""));
    }

    @Test void legacyGrantWarnsThenExpiresWithoutSendingAnEmptyRefresh() {
        http.override=Provider.ok("""
                {"access_token":"access","token_type":"Bearer","expires_in":60}
                """);
        var oauth=connected();
        assertTrue(oauth.warning("a",REF).contains("续期"));
        assertEquals("access",oauth.token("a",REF));
        now+=60;
        assertThrows(ConnectorOAuth.AuthorizationLost.class,()->oauth.warning("a",REF));
        assertTrue(assertThrows(ConnectorOAuth.AuthorizationLost.class,()->oauth.token("a",REF))
                .getMessage().contains("重新认证"));
        assertEquals(1,http.exchanges);
    }

    @Test void refreshSurvivesTwoExpiriesWithNoReplacementRefreshToken() {
        var oauth=connected();
        now+=10;
        assertNull(oauth.warning("a",REF));
        http.override=Provider.ok("""
                {"access_token":"second","token_type":"Bearer","expires_in":60}
                """);
        assertEquals("second",oauth.token("a",REF));
        now+=61;
        http.override=null;
        assertEquals("next-grant",oauth.token("a",REF));
        assertEquals(3,http.exchanges);
    }

    @Test void transientFailureRetainsGrantAndRevocationHasSafeGuidance() {
        var oauth=connected();
        now+=10;
        http.override=new ConnectorHttp.Response(503,Map.of(),"bad gateway");
        assertThrows(ConnectorOAuth.TokenFailure.class,()->oauth.token("a",REF));
        http.override=new ConnectorHttp.Response(400,Map.of(),"""
                {"error":"invalid_grant","error_description":"sensitive"}
                """);
        var lost=assertThrows(ConnectorOAuth.AuthorizationLost.class,()->oauth.token("a",REF));
        assertFalse(lost.getMessage().contains("sensitive"));
        assertTrue(lost.getMessage().contains("应用连接"));
        assertEquals(1,store.record.version());
    }

    @Test void concurrentReadsShareOneRefresh() throws Exception {
        var oauth=client("");
        String state=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery()).get("state");
        oauth.finish("a",state,"code+with spaces",ISSUER);
        var started=new CountDownLatch(1);
        var otherRead=new CountDownLatch(1);
        http.afterSend=() -> {
            store.onRead=otherRead::countDown;
            started.countDown();
            try {
                assertTrue(otherRead.await(3,TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=pool.submit(()->oauth.token("a",REF));
            assertTrue(started.await(3,TimeUnit.SECONDS));
            var second=pool.submit(()->oauth.token("a",REF));
            assertEquals("next-grant",first.get(3,TimeUnit.SECONDS));
            assertEquals("next-grant",second.get(3,TimeUnit.SECONDS));
        }
        assertEquals(2,http.exchanges);
    }

    @Test void requestsResourceScopesWithoutAChallengeScope() {
        http.challenge="Bearer resource_metadata=\"https://tools.example/meta\"";
        var request=fields(URI.create(client("").start("a",URL,REF)).getRawQuery());
        assertEquals("tasks.read tasks.write",request.get("scope"));
    }

    @Test void malformedResourceScopeCannotInsertAnotherPermission() {
        http.scopes="tasks.read another";
        assertThrows(IllegalArgumentException.class,()->client("").start("a",URL,REF));
        assertEquals(0,http.registrations);
    }

    @Test void ignoresScopeFromUnrelatedAuthenticationScheme() {
        http.challenge="Basic realm=\"private\", scope=\"all\"";
        var request=fields(URI.create(client("").start("a",URL,REF)).getRawQuery());
        assertEquals("tasks.read tasks.write",request.get("scope"));
    }

    @Test void doesNotBorrowScopeFromTrailingBasicChallenge() {
        http.challenge="Bearer realm=\"private\", Basic scope=\"all\"";
        assertEquals("tasks.read tasks.write",fields(URI.create(client("").start("a",URL,REF)).getRawQuery()).get("scope"));
    }

    @Test void missingRequiredIssuerNeverSendsCode() {
        var oauth=client("");
        String state=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery()).get("state");
        var error=assertThrows(IllegalArgumentException.class,()->oauth.finish("a",state,"sensitive-code"));
        assertFalse(error.getMessage().contains("sensitive-code"));
        assertEquals(0,http.exchanges);
    }

    @Test void badDiscoveryOrPkceIsRefusedBeforeClientRegistration() {
        var oauth=client("");
        http.mismatchedIssuer=true;
        assertThrows(IllegalArgumentException.class,()->oauth.start("a",URL,REF));
        http.mismatchedIssuer=false;
        http.pkce=false;
        assertThrows(IllegalArgumentException.class,()->oauth.start("a",URL,REF));
        assertEquals(0,http.registrations);
    }

    @Test void issuerMismatchConsumesStateAndNeverSendsCode() {
        var oauth=client("");
        String state=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery()).get("state");
        assertThrows(IllegalArgumentException.class,()->oauth.finish("a",state,"bad-code",ISSUER+"/"));
        assertThrows(IllegalArgumentException.class,()->oauth.finish("a",state,"good-code",ISSUER));
        assertEquals(0,http.exchanges);
    }

    @Test void revokedDuringExchangeCannotBeResurrected() {
        var oauth=client("");
        String state=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery()).get("state");
        http.afterSend=() -> oauth.revoke("a",REF);
        assertThrows(IllegalArgumentException.class,()->oauth.finish("a",state,"code+with spaces",ISSUER));
        assertThrows(IllegalArgumentException.class,()->oauth.token("a",REF));
        assertEquals(1,http.exchanges);
    }

    @Test void pinnedOidcClientBindsIssuerAndRequestsAllConfiguredScopes(@TempDir Path temp) throws IOException {
        var path=temp.resolve("oauth.json");
        Files.writeString(path, """
                [{"endpoint":"https://tools.example/mcp","issuer":"https://login.example/users",
                  "discovery":"oidc","clientId":"private","clientSecret":"private-value",
                  "method":"client_secret_post","scope":"read compose modify filters"}]
                """);
        http.challenge="Bearer resource_metadata=\"https://unrelated.example/meta\"";
        var oauth=client(path.toString());
        http.mismatchedIssuer=true;
        assertThrows(IllegalArgumentException.class,()->oauth.start("a",URL,REF));
        http.mismatchedIssuer=false;
        var query=fields(URI.create(oauth.start("a",URL,REF)).getRawQuery());
        assertEquals("read compose modify filters",query.get("scope"));
        assertFalse(query.containsKey("client_secret"));
        assertEquals(0,http.registrations);
        assertEquals(REF,oauth.finish("a",query.get("state"),"code+with spaces",ISSUER));
        assertNull(http.authorization);
    }

    @Test void manualRegistrationIsCheckedAgainAfterConfigChanges(@TempDir Path temp) throws IOException {
        http.registration=false;
        var path=temp.resolve("clients.json");
        Files.writeString(path,"[]");
        var oauth=client(path.toString());
        var required=java.util.Set.of(URL,URL+"/other");
        assertEquals(required,oauth.missingClients(required));
        var failure=assertThrows(ConnectorOAuth.SetupFailure.class,()->oauth.start("a",URL,REF));
        assertTrue(failure.getMessage().contains("不提供动态注册"));
        assertNull(store.record);
        Files.writeString(path, """
                [{"endpoint":"https://tools.example/mcp","issuer":"https://login.example/users",
                  "clientId":"local","clientSecret":"never-return","method":"client_secret_post","scope":"read:user"}]
                """);
        assertEquals(java.util.Set.of(URL+"/other"),oauth.missingClients(required));
        var url=oauth.start("a",URL,REF);
        assertFalse(url.contains("never-return"));
        assertEquals("local",fields(URI.create(url).getRawQuery()).get("client_id"));
        assertEquals(0,http.registrations);
        Files.writeString(path,"never-return");
        assertEquals(required,oauth.missingClients(required));
        var bad=assertThrows(ConnectorOAuth.SetupFailure.class,()->oauth.start("b",URL,REF));
        assertFalse(bad.getMessage().contains("never-return"));
    }

    @Test void pinnedClientSecretOnlyReachesTokenEndpoint(@TempDir Path temp) throws IOException {
        var path=temp.resolve("oauth.json");
        Files.writeString(path, """
                [{"endpoint":"https://tools.example/mcp","issuer":"https://login.example/users",
                  "clientId":"private","clientSecret":"private-value","scope":"tasks.limited"}]
                """);
        var oauth=client(path.toString());
        String url=oauth.start("a",URL,REF);
        assertFalse(url.contains("private-value"));
        assertFalse(store.record.sealed().contains("private-value"));
        assertEquals("tasks.limited",fields(URI.create(url).getRawQuery()).get("scope"));
        assertEquals(0,http.registrations);
        var state=fields(URI.create(url).getRawQuery()).get("state");
        assertEquals(REF,oauth.finish("a",state,"code+with spaces",ISSUER));
        assertEquals("Basic "+Base64.getEncoder().encodeToString("private:private-value".getBytes(UTF_8)),http.authorization);
    }
}
