package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS", matches="1")
class WechatHostTest {
    private final ObjectMapper json=new ObjectMapper();
    private final String owner=UUID.randomUUID().toString();

    // No network. The controller still has to use real migrations, transactions and revision checks.
    class Fake implements WechatHost.Service {
        String account, identity="", state="awaiting_scan", kind="login";
        boolean alive=true;
        int tokens;
        public boolean alive() { return alive; }
        public String server() { return "test"; }
        public String base() { return "http://127.0.0.1:0/v1"; }
        public void close() { alive=false; }
        public JsonNode call(String method,String path,Object body,String id) {
            if (path.equals("/accounts")) {
                if ("POST".equals(method)) account=json.valueToTree(body).path("id").asString();
                return json.valueToTree(Map.of("items",account==null?List.of():List.of(Map.of("id",account))));
            }
            if (path.equals("/tokens")) {
                tokens++;
                return json.valueToTree(Map.of("token","fixture"));
            }
            if (path.endsWith("/auth/login") || path.endsWith("/logout")) {
                assertNotNull(UUID.fromString(id));
                kind=path.endsWith("/logout")?"logout":"login";
                return json.valueToTree(Map.of("id","operation"));
            }
            if (path.endsWith("/account-operations/operation"))
                return json.valueToTree(Map.of("id","operation","accountId",account,"kind",kind,"state",state,
                        "result",Map.of("qrAvailable",true,"qrGeneration",2)));
            if (path.endsWith("/auth/disconnect")) return json.createObjectNode();
            assertEquals("/accounts/"+account,path);
            return json.valueToTree(Map.of("id",account,"ownUsername",identity,"authenticated",!identity.isEmpty(),"connection","online"));
        }
        public byte[] exchange(String method,String path,Object body,String id) {
            assertTrue(path.endsWith("/account-operations/operation/qr?generation=2"));
            return new byte[]{(byte)137,80,78,71,13,10,26,10};
        }
    }

    @Test void loginAndRebind(@TempDir Path data) {
        org.junit.jupiter.api.Assumptions.assumeTrue(WechatProcess.installed());
        String schema="wx_"+UUID.randomUUID().toString().replace("-","");
        var env=System.getenv();
        var source=new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.getOrDefault("LINKMIND_DB_PORT","5432")+"/linkmind_demo?currentSchema="+schema,
                env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var db=new JdbcTemplate(source);
        db.execute("CREATE SCHEMA "+schema);
        try(var context=new AnnotationConfigApplicationContext()) {
            var migration=new ConversationSchema(source);
            migration.ensureReady();
            context.registerBean(DataSource.class,()->source);
            context.scan("com.linkmind.persistence");
            context.refresh();
            var channels=context.getBean(ChannelMapper.class);
            var store=context.getBean(WechatStore.class);
            var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
            var settings=new StandardEnvironment();
            settings.getPropertySources().addFirst(new MapPropertySource("wx",Map.of("linkmind.wechat.data",data.toString())));
            var fake=new Fake();
            var host=new WechatHost(null,migration,channels,store,json,tx,settings) {
                @Override Service open(Path path,String server) throws java.io.IOException {
                    Files.createDirectories(path);
                    Files.writeString(path.resolve("registry.sqlite"),"fixture");
                    fake.alive=true;
                    return fake;
                }
            };
            assertEquals("OFF",host.status(owner).state());
            var scan=host.change(owner,new WechatHost.Command("CONNECT",null));
            assertEquals("SCAN",scan.state());
            assertNotNull(scan.qr());
            assertNull(host.endpoint());
            assertEquals("OCCUPIED",host.status("other").state());
            assertThrows(ResponseStatusException.class,()->host.change("other",new WechatHost.Command("CANCEL",scan.revision())));
            var pause=host.change(owner,new WechatHost.Command("CANCEL",scan.revision()));
            assertFalse(fake.alive);
            assertNull(host.status(owner).qr());
            host.change(owner,new WechatHost.Command("CONNECT",pause.revision()));
            fake.state="awaiting_approval";
            assertNull(host.status(owner).qr());
            fake.state="succeeded";
            fake.identity="assistant";
            var confirm=host.status(owner);
            assertEquals("CONFIRM",confirm.state());
            assertTrue(channels.application(owner,"wechat").isEmpty());
            assertThrows(ResponseStatusException.class,()->host.change(owner,new WechatHost.Command("CONFIRM",scan.revision())));
            var online=host.change(owner,new WechatHost.Command("CONFIRM",confirm.revision()));
            assertEquals("ONLINE",online.state());
            assertEquals(1,fake.tokens);
            var account=channels.application(owner,"wechat").orElseThrow();
            assertFalse(account.enabled());
            assertFalse(channels.permissions(owner,account.id()).orElseThrow().receiveReplies());
            assertEquals("assistant",account.ownUsername());
            fake.identity="someone-else";
            assertEquals("MISMATCH",host.status(owner).state());
            assertNull(host.endpoint());
            fake.identity="assistant";
            assertEquals("ONLINE",host.status(owner).state());
            var logout=host.change(owner,new WechatHost.Command("LOGOUT",online.revision()));
            assertEquals("LOGGED_OUT",logout.state());
            assertFalse(fake.alive);
            host.change(owner,new WechatHost.Command("REMOVE",logout.revision()));
            assertTrue(channels.application(owner,"wechat").isEmpty());
            assertNull(store.installed());
        } finally { db.execute("DROP SCHEMA "+schema+" CASCADE"); }
    }
}
