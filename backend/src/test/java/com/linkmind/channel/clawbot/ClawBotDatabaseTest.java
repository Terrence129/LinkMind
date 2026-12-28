package com.linkmind.channel.clawbot;

import com.linkmind.LinkMindApplication;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.connector.oauth.ConnectorVault;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
class ClawBotDatabaseTest {
    private static final ObjectMapper json=new ObjectMapper();
    private static final String token="synthetic-clawbot-token",peer="abc@im.wechat",botId="bot@im.bot";
    private final HttpClient http=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    private String origin;

    static class Fixture {
        @Bean @Primary Bot bot(ConnectorVault vault) { return new Bot(vault); }
    }

    static class Bot extends ClawBotApi {
        final Queue<List<JsonNode>> updates=new ConcurrentLinkedQueue<>();
        final List<JsonNode> sent=new CopyOnWriteArrayList<>();
        volatile String cursor="";
        volatile boolean noReceipt;
        Bot(ConnectorVault vault) { super(json,vault); }

        @Override JsonNode execute(HttpRequest request) {
            assertEquals("ilinkai.weixin.qq.com",request.uri().getHost());
            var result=json.createObjectNode().put("ret",0);
            var uri=request.uri();
            var authorization=request.headers().firstValue("Authorization");
            if (uri.getPath().endsWith("/get_qrcode_status")) {
                assertTrue(authorization.isEmpty());
                assertTrue(uri.getRawQuery().startsWith("qrcode=qr%2F%2B"));
                if (!uri.getRawQuery().endsWith("&verify_code=0071")) return result.put("status","need_verifycode");
                return result.put("status","confirmed").put("ilink_bot_id",botId).put("ilink_user_id",peer)
                        .put("bot_token",token).put("baseurl",ORIGIN+"/");
            }
            var subscriber=HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8);
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
                public void onSubscribe(Flow.Subscription s) { subscriber.onSubscribe(s); }
                public void onNext(java.nio.ByteBuffer bytes) { subscriber.onNext(List.of(bytes)); }
                public void onError(Throwable e) { subscriber.onError(e); }
                public void onComplete() { subscriber.onComplete(); }
            });
            var body=json.readTree(subscriber.getBody().toCompletableFuture().join());
            if (uri.getPath().endsWith("/get_bot_qrcode")) {
                assertTrue(authorization.isEmpty());
                assertEquals("bot_type=3",uri.getQuery());
                assertTrue(body.path("local_token_list").isArray());
                return result.put("qrcode","qr/+").put("qrcode_img_content","https://example.invalid/scan");
            }
            assertEquals("Bearer "+token,authorization.orElseThrow());
            assertEquals("ilink_bot_token",request.headers().firstValue("AuthorizationType").orElseThrow());
            if (uri.getPath().endsWith("/getupdates")) {
                cursor=body.path("get_updates_buf").asString("");
                var batch=updates.poll();
                if (batch!=null) {
                    var items=result.putArray("msgs");
                    batch.forEach(items::add);
                    result.put("get_updates_buf","cursor-"+batch.getFirst().path("message_id").asString());
                }
                return result;
            }
            assertTrue(uri.getPath().endsWith("/sendmessage"));
            var msg=body.path("msg");
            assertEquals(peer,msg.path("to_user_id").asString());
            sent.add(msg);
            return noReceipt ? result : result.put("message_id",800+sent.size());
        }

        ObjectNode message(long n,String text) {
            var msg=json.createObjectNode().put("message_id",new java.math.BigInteger(Long.toUnsignedString(n)))
                    .put("create_time_ms",System.currentTimeMillis()).put("from_user_id",peer).put("to_user_id",botId)
                    .put("message_type",1).put("message_state",2).put("context_token","context-"+n);
            msg.putArray("item_list").addObject().put("type",1).putObject("text_item").put("text",text);
            return msg;
        }
    }

    private JsonNode request(String path,Object input) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(origin+"/api/"+path)).header("Origin",origin);
        if (input!=null) req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(input)));
        var response=http.send(req.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(path.endsWith("owner-unlink")?204:200,response.statusCode(),path+" "+response.body());
        for (String secret:List.of(token,"qr/+","context-","cursor-")) assertFalse(response.body().contains(secret));
        return json.readTree(response.body());
    }

    private void await(BooleanSupplier condition) throws Exception {
        for (int i=0;i<160;i++) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        fail("ClawBot condition timed out");
    }

    @Test void fromScanToPairedAssistantAndUnbind() throws Exception {
        String schema="cb_"+UUID.randomUUID().toString().replace("-","");
        String url="jdbc:postgresql://127.0.0.1:"+System.getenv().getOrDefault("LINKMIND_DB_PORT","5432")+"/linkmind_demo?currentSchema="+schema;
        var db=new JdbcTemplate(new DriverManagerDataSource(url,System.getenv().getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                System.getenv().getOrDefault("LINKMIND_DB_PASSWORD","")));
        var model=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        model.createContext("/",exchange->{
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type","text/event-stream");
            exchange.sendResponseHeaders(200,0);
            try (var out=exchange.getResponseBody()) {
                out.write("""
                    data: {"choices":[{"index":0,"delta":{"content":"收到"},"finish_reason":null}]}

                    data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8));
            }
        });
        model.start();
        int port;
        try (var free=new ServerSocket(0,0,InetAddress.getByName("127.0.0.1"))) { port=free.getLocalPort(); }
        origin="http://127.0.0.1:"+port;
        db.execute("CREATE SCHEMA "+schema);
        try (var context=new SpringApplicationBuilder(LinkMindApplication.class,Fixture.class).profiles("replay").run(
                "--server.port="+port,"--spring.datasource.url="+url,"--linkmind.replay.password-a=test1","--linkmind.replay.password-b=test2",
                "--LINKMIND_CONNECTOR_KEY="+Base64.getEncoder().encodeToString(new byte[32]),"--linkmind.model.primary.id=fixture",
                "--linkmind.model.primary.provider=fixture","--linkmind.model.primary.key=test","--linkmind.model.primary.protocol=deepseek-chat",
                "--linkmind.model.primary.url=http://127.0.0.1:"+model.getAddress().getPort()+"/v1/chat/completions",
                "--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072","--LINKMIND_CUSTOM_MAX_OUTPUT=16384","--linkmind.web.origin="+origin)) {
            var bot=context.getBean(Bot.class);
            var channels=context.getBean(ChannelMapper.class);
            var store=context.getBean(ClawBotStore.class);
            request("session",Map.of("username","replay-a","password","test1"));
            var apps=request("channel/inbox?app=clawbot",null).path("apps").toString();
            assertTrue(apps.contains("wechat") && apps.contains("clawbot"));
            var attempt=request("channel/clawbot/login",Map.of()).path("attempt");
            assertTrue(request("channel/clawbot/cancel",Map.of("attempt",attempt)).asBoolean());
            assertEquals("expired",request("channel/clawbot/poll",Map.of("attempt",attempt,"pin","0071")).path("status").asString());
            if ("1".equals(System.getenv("LINKMIND_CLAWBOT_UI"))) {
                var ui=new ProcessBuilder("node","../scripts/replay-clawbot-ui.mjs",origin).inheritIO().start();
                assertEquals(0,ui.waitFor());
            } else {
                var scan=request("channel/clawbot/login",Map.of()).path("attempt");
                assertEquals("pin",request("channel/clawbot/poll",Map.of("attempt",scan)).path("status").asString());
                assertEquals("confirmed",request("channel/clawbot/poll",Map.of("attempt",scan,"pin","0071")).path("status").asString());
            }
            var bound=request("channel?app=clawbot",null);
            assertFalse(bound.path("enabled").asBoolean());
            var id=UUID.fromString(bound.path("permissions").path("connection").asString());
            assertNotEquals(token,store.account(id).cipher());
            var enabled=request("channel/enable?app=clawbot",Map.of("application","clawbot","connection",id,"version",1,
                    "provider","fixture","model","fixture"));
            assertTrue(enabled.path("enabled").asBoolean());
            var thread=request("channel/inbox?app=clawbot",null).path("threads").get(0).path("id").asString();
            String code=request("channel/threads/"+thread+"/owner-link",Map.of()).path("code").asString();
            bot.updates.add(List.of(bot.message(1,"未配对"),bot.message(2,code).put("from_user_id","other"),
                    bot.message(3,code).put("to_user_id","other"),bot.message(4,code).put("group_id","group")));
            await(()->bot.cursor.equals("cursor-1"));
            assertTrue(channels.ownerLink("replay-a",id).filter(link->link.subjectId()!=null).isEmpty());
            assertNull(store.latest(id));
            bot.updates.add(List.of(bot.message(5,code),bot.message(6,"旧批次")));
            await(()->channels.ownerLink("replay-a",id).filter(link->link.identifies(peer)).isPresent());
            assertNull(store.latest(id));
            var grants=(ObjectNode)request("channel?app=clawbot",null).path("permissions");
            assertFalse(grants.path("mediaRead").asBoolean());
            var allowed=request("channel/permissions?app=clawbot",grants.put("mediaRead",true)).path("permissions");
            assertFalse(allowed.path("archiveRead").asBoolean());
            var incoming=bot.message(-2,"请答复");
            ((tools.jackson.databind.node.ArrayNode)incoming.get("item_list")).addObject().put("type",2)
                    .putObject("image_item").putObject("media").put("full_url","https://example.invalid/media-handle");
            bot.updates.add(List.of(incoming,incoming));
            await(()->db.queryForObject("SELECT count(*) FROM channel_event WHERE send_state='ACCEPTED'",Integer.class)>0);
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE owner_turn",Integer.class));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM conversation_turn WHERE entry='MAIN'",Integer.class));
            assertEquals(1,bot.sent.size());
            assertEquals("context--2",bot.sent.getFirst().path("context_token").asString());
            assertEquals("收到",bot.sent.getFirst().path("item_list").get(0).path("text_item").path("text").asString());
            var row=store.message(id,Long.toUnsignedString(-2));
            assertNotEquals("context--2",row.context());
            assertFalse(row.image().contains("media-handle"));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE image_cursor IS NOT NULL",Integer.class));
            assertFalse(store.account(id).cursor().startsWith("cursor-"));
            var page=request("channel/threads/"+thread+"/messages",null).toString();
            assertTrue(page.contains("收到") && page.contains("请答复") && !page.contains(code) && !page.contains("media-handle"));
            var route=channels.connection("replay-a",id).orElseThrow();
            var delivery=context.getBean(ClawBotDelivery.class);
            assertEquals("CANCELLED",delivery.sendText(route,UUID.randomUUID(),peer,"过期",()->false).state());
            assertEquals("CANCELLED",delivery.sendText(route,UUID.randomUUID(),"other","越权",()->true).state());
            bot.noReceipt=true;
            var op=UUID.randomUUID();
            assertEquals("UNKNOWN",delivery.sendText(route,op,peer,"核对",()->true).state());
            assertEquals("UNKNOWN",delivery.sendText(route,op,peer,null,()->true).state());
            assertEquals(2,bot.sent.size());
            bot.noReceipt=false;
            var control="channel/clawbot/threads/"+thread+"/actions";
            var revision=request(control+"/control",null).path("status").path("control").path("revision").asLong();
            var manual=UUID.randomUUID();
            assertEquals("ACCEPTED",request(control,Map.of("kind","TEXT","target",thread,"confirmed",true,
                    "text","手动","id",manual,"revision",revision)).path("state").asString());
            assertEquals("ACCEPTED",delivery.sendText(route,manual,peer,null,()->true).state());
            assertEquals(3,bot.sent.size());
            bot.updates.add(List.of(incoming.deepCopy().put("delete_time_ms",System.currentTimeMillis())));
            await(()->store.message(id,row.id()).image()==null);
            assertNull(store.message(id,row.id()).context());
            assertTrue(request("channel/threads/"+thread+"/messages",null).toString().contains("[消息已撤回]"));
            request("channel/threads/"+thread+"/owner-unlink",Map.of());
            assertEquals("CANCELLED",delivery.sendText(route,UUID.randomUUID(),peer,"已解配",()->true).state());
            var p=request("channel?app=clawbot",null).path("permissions");
            var off=request("channel/disable?app=clawbot",Map.of("connection",id,"version",p.path("version")));
            request("channel/clawbot/unbind",Map.of("connection",id,"version",off.path("permissions").path("version")));
            assertNull(store.account(id));
            assertNull(store.message(id,Long.toUnsignedString(-2)).context());
            assertTrue(channels.application("replay-a","clawbot").isEmpty());
        } finally {
            model.stop(0);
            db.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
}
