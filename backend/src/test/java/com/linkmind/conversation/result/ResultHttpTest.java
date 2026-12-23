package com.linkmind.conversation.result;

import com.linkmind.conversation.ConversationSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.web.server.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_DATABASE_TESTS", matches = "1")
@EnabledIfEnvironmentVariable(named = "LINKMIND_MEMORY_TEST_SCHEMA", matches = "memory_test_[a-f0-9]{32}")
@EnabledIfEnvironmentVariable(named = "LINKMIND_DB_PORT", matches = "(?!5432$)[1-9][0-9]{0,4}")
class ResultHttpTest {
    // Boot just the real account, MVC and result paths. No project settings file, admin bootstrap or job runners.
    @EnableAutoConfiguration
    @ComponentScan(basePackages = {"com.linkmind.account", "com.linkmind.persistence"},
            excludeFilters = @ComponentScan.Filter(type = FilterType.REGEX, pattern = "com\\.linkmind\\.account\\.AdminSetup"))
    static class Web {}

    private static final String ORIGIN = "http://127.0.0.1:5173";
    private String api;

    private static HttpClient client() {
        return HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    }

    private HttpResponse<String> send(HttpClient client, String path, String origin, String owner, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(api + path)).timeout(Duration.ofSeconds(45));
        if (origin != null) request.header("Origin", origin);
        if (owner != null) request.header("X-LinkMind-Owner", owner);
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test void accountOriginAndSessionVersionCheckedOnResultPaths() throws Exception {
        int port = Integer.parseInt(System.getenv("LINKMIND_DB_PORT"));
        assertTrue(port != 5432 && port <= 65535);
        String schema = "memory_test_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + port + "/linkmind_demo?currentSchema=" + schema,
                System.getenv().getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")),
                System.getenv().getOrDefault("LINKMIND_DB_PASSWORD", ""));
        var db = new JdbcTemplate(source);
        db.execute("CREATE SCHEMA " + schema);
        try (var context = new AnnotationConfigServletWebServerApplicationContext();
             var browser = client(); var other = client()) {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            sources.addFirst(new MapPropertySource("isolated", Map.of(
                    "server.address", "127.0.0.1", "server.port", 0, "linkmind.web.origin", ORIGIN)));
            context.registerBean(DataSource.class, () -> source);
            context.register(Web.class, ConversationSchema.class, ResultController.class, ResultBindings.class);
            context.refresh();
            api = "http://127.0.0.1:" + context.getWebServer().getPort() + "/api/";

            String result = "turns/" + UUID.randomUUID() + "/results/" + UUID.randomUUID();
            String detail = result + "?revision=1";
            String commands = result + "/commands";
            String recipients = result + "/recipients?revision=1";
            assertEquals(401, send(browser, detail, null, null, null).statusCode());
            assertEquals(401, send(browser, recipients, null, null, null).statusCode());

            String password = UUID.randomUUID().toString();
            String credentials = "{\"username\":\"fixtureA\",\"password\":\"" + password + "\"}";
            var signup = send(browser, "session/register", ORIGIN, null, credentials);
            assertEquals(201, signup.statusCode());
            String owner = ResultPlan.read(signup.body()).path("owner").asString();
            assertEquals(401, send(browser, detail, null, UUID.randomUUID().toString(), null).statusCode());
            assertEquals(403, send(browser, commands, "https://invalid.example", owner, "{}").statusCode());
            assertEquals(403, send(browser, commands, null, owner, "{}").statusCode());
            var invalid = send(browser, commands, ORIGIN, owner, "{\"owner\":\"fixture-private-marker\"}");
            assertEquals(422, invalid.statusCode());
            assertFalse(invalid.body().contains("fixture-private-marker"));
            assertEquals("private, no-store", invalid.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(422, send(browser, result + "/preview", ORIGIN, owner, "{\"x\":1,\"x\":2}").statusCode());
            assertEquals(422, send(browser, result + "/projections", ORIGIN, owner, "{}").statusCode());
            assertEquals(422, send(browser, result + "/evidence/constructor?revision=1", null, owner, null).statusCode());
            assertEquals(422, send(browser, detail + "&revision=1", null, owner, null).statusCode());
            assertEquals(422, send(browser, recipients + "&owner=x", null, owner, null).statusCode());
            var directory = send(browser, recipients, null, owner, null);
            assertEquals(404, directory.statusCode());
            assertEquals("private, no-store", directory.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(404, send(browser, commands + "/" + UUID.randomUUID(), null, owner, null).statusCode());
            var recovery = commands + "/" + UUID.randomUUID();
            assertEquals(403, send(browser, recovery, null, owner, "{}").statusCode());
            assertEquals(422, send(browser, recovery, ORIGIN, owner, "{\"force\":true}").statusCode());
            assertEquals(404, send(browser, recovery, ORIGIN, owner, "{}").statusCode());
            var unknown = send(browser, detail, null, owner, null);
            assertEquals(404, unknown.statusCode());
            assertFalse(unknown.body().contains("turns/"));

            // Rotation in another login invalidates the old session, even when its expected owner still matches.
            assertEquals(200, send(other, "session", ORIGIN, null, credentials).statusCode());
            String change = "{\"currentPassword\":\"" + password + "\",\"newPassword\":\"" + UUID.randomUUID() + "\"}";
            assertEquals(204, send(other, "session/password", ORIGIN, owner, change).statusCode());
            assertEquals(401, send(browser, recipients, null, owner, null).statusCode());
            assertEquals(401, send(browser, detail, null, owner, null).statusCode());
            assertEquals(404, send(other, detail, null, owner, null).statusCode());
            var second = send(browser, "session/register", ORIGIN, null, credentials.replace("fixtureA", "fixtureB"));
            assertEquals(201, second.statusCode());
            assertEquals(401, send(browser, detail, null, owner, null).statusCode());
            assertEquals(404, send(browser, detail, null, null, null).statusCode());
            assertEquals(0, db.queryForObject("SELECT count(*) FROM conversation_result_command", Integer.class));
        } finally {
            db.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }
}
