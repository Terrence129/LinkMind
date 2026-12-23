package com.linkmind.connector.finance;

import com.linkmind.LinkMindApplication;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.finance.data.source.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.*;
import java.net.http.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real cold starts. No installed application database, account, model or connector is used. */
@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="(?!5432$)[1-9][0-9]{3,4}")
class FinancialStartupDatabaseTest {
    private final String schema="sources_test_"+UUID.randomUUID().toString().replace("-","");
    private final String base="jdbc:postgresql://127.0.0.1:"+System.getenv("LINKMIND_DB_PORT")+"/";

    private ConfigurableApplicationContext boot(String url) {
        return new SpringApplicationBuilder(LinkMindApplication.class).profiles("replay").run(
                "--server.port=0","--server.address=127.0.0.1","--spring.datasource.url="+url,
                "--linkmind.replay.password-a=alpha","--linkmind.replay.password-b=beta","--linkmind.finance.offers=[]",
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.protocol=deepseek-chat","--linkmind.model.primary.key=fixture",
                "--linkmind.model.primary.url=http://127.0.0.1:1/unused","--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072",
                "--LINKMIND_CUSTOM_MAX_OUTPUT=16384","--spring.datasource.hikari.connection-timeout=800",
                "--spring.datasource.hikari.validation-timeout=400");
    }

    @Test void missingDatabaseStillServesAnHonestHealthFailure() throws Exception {
        try (var context=boot(base+schema); var http=HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            var health=URI.create("http://127.0.0.1:"+context.getEnvironment().getProperty("local.server.port")+"/api/health");
            var response=http.send(HttpRequest.newBuilder(health).timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503,response.statusCode());
            assertTrue(response.body().contains("down"));
            assertFalse(context.getBean(ConversationSchema.class).isReady());
        }
    }

    @Test void reconciliationRunsOnlyAfterTheRealMigrationAndRetiresRemovedOffers() {
        String url=base+"linkmind_demo?currentSchema="+schema;
        var sql=new JdbcTemplate(new DriverManagerDataSource(url,System.getenv().getOrDefault("LINKMIND_DB_USER",
                System.getProperty("user.name")),System.getenv().getOrDefault("LINKMIND_DB_PASSWORD","")));
        sql.execute("CREATE SCHEMA "+schema);
        var id=UUID.randomUUID();
        try {
            try (var context=boot(url)) {
                var migrations=context.getBean(ConversationSchema.class);
                var sources=context.getBean(FinancialSources.class);
                assertFalse(migrations.isReady());
                sources.maintain();
                assertTrue(sql.queryForObject("SELECT to_regclass('finance_rights') IS NULL",Boolean.class));
                migrations.ensureReady();
                var rights=context.getBean(SourceRights.class);
                var now=Instant.now();
                rights.db().insert(new RightsMapper.Grant("replay-a",id,1,"issuer","LOCAL","HK","identity","local",
                        "offer/removed",null,null,now.minusSeconds(1),now.plusSeconds(3600),"{}"));
                assertTrue(rights.db().current("replay-a",id).isPresent());
            }
            try (var restarted=boot(url)) {
                var migrations=restarted.getBean(ConversationSchema.class);
                var rights=restarted.getBean(SourceRights.class);
                assertFalse(migrations.isReady());
                assertTrue(rights.db().current("replay-a",id).isPresent());
                restarted.getBean(TransactionTemplate.class).executeWithoutResult(request -> {
                    migrations.ensureReady();
                    request.setRollbackOnly();
                });
                assertTrue(migrations.isReady());
                assertTrue(rights.db().current("replay-a",id).isEmpty());
            }
        } finally {
            sql.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
}
