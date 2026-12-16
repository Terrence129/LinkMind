package com.linkmind.channel.telegram;

import com.linkmind.LinkMindApplication;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.conversation.notice.NoticeService;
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

import java.net.*;
import java.net.http.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="LINKMIND_CONCURRENCY_TESTS",matches="1")
class TelegramDatabaseTest {
    private static final ObjectMapper json=new ObjectMapper();
    private static final String token="12345:synthetic-telegram-credential";
    private final HttpClient http=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
    private String origin;

    static class Fixture {
        @Bean @Primary Bot bot(TelegramStore store,ConnectorVault vault) { return new Bot(store,vault); }
    }

    static class Bot extends TelegramApi {
        final Queue<JsonNode> updates=new ConcurrentLinkedQueue<>();
        final List<JsonNode> sent=new CopyOnWriteArrayList<>();
        Bot(TelegramStore store,ConnectorVault vault) { super(store,vault,json); }

        @Override JsonNode request(String key,String method,Object data) {
            assertEquals(token,key);
            JsonNode body=json.valueToTree(data);
            return switch (method) {
                case "getMe" -> json.readTree("{\"id\":12345,\"is_bot\":true,\"username\":\"LinkBot\"}");
                case "getWebhookInfo" -> json.readTree("{\"url\":\"\"}");
                case "getUpdates" -> {
                    long offset=body.path("offset").asLong();
                    updates.removeIf(u->u.path("update_id").asLong()<offset);
                    yield json.valueToTree(updates);
                }
                case "sendMessage" -> {
                    sent.add(body);
                    var result=json.createObjectNode().put("date",Instant.now().getEpochSecond()).put("message_id",500+sent.size())
                            .put("text",body.path("text").asString());
                    result.putObject("from").put("id",12345);
                    long chat=body.path("chat_id").asLong();
                    result.putObject("chat").put("id",chat).put("type",chat>0?"private":"supergroup");
                    if (body.has("message_thread_id")) result.put("is_topic_message",true).put("message_thread_id",body.path("message_thread_id").asInt());
                    yield result;
                }
                default -> throw new AssertionError(method);
            };
        }

        void update(int id,long chat,String text) {
            var update=json.createObjectNode().put("update_id",id);
            var m=update.putObject("message").put("message_id",id).put("text",text).put("date",Instant.now().getEpochSecond()+1);
            m.putObject("from").put("id",71).put("first_name","测试").put("is_bot",false);
            m.putObject("chat").put("id",chat).put("type",chat>0?"private":"supergroup").put("title","群");
            if (chat<0) {
                m.put("message_thread_id",66).put("is_topic_message",true);
                if (text.startsWith("@LinkBot")) m.putArray("entities").addObject().put("type","mention").put("offset",0).put("length",8);
            }
            updates.add(update);
        }
    }

    private JsonNode request(String path,Object input) throws Exception {
        var req=HttpRequest.newBuilder(URI.create(origin+"/api/"+path)).header("Origin",origin);
        if (input!=null) req.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(input)));
        var response=http.send(req.build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(path.endsWith("/turns") ? 202 : 200,response.statusCode(),path+" "+response.body());
        assertFalse(response.body().contains(token));
        return json.readTree(response.body());
    }

    private void await(BooleanSupplier condition) throws Exception {
        for (int i=0;i<150;i++) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        fail("Telegram condition timed out");
    }

    @Test void fromSettingsToNativeReceipt() throws Exception {
        String schema="tg_"+UUID.randomUUID().toString().replace("-","");
        String url="jdbc:postgresql://127.0.0.1:"+System.getenv().getOrDefault("LINKMIND_DB_PORT","5432")+"/linkmind_demo?currentSchema="+schema;
        var db=new JdbcTemplate(new DriverManagerDataSource(url,System.getenv().getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                System.getenv().getOrDefault("LINKMIND_DB_PASSWORD","")));
        var model=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var proposals=new ConcurrentLinkedQueue<String>();
        model.createContext("/",exchange->{
            var input=json.readTree(exchange.getRequestBody()).path("messages");
            var last=input.path(input.size()-1);
            String proposal="user".equals(last.path("role").asString("")) && last.path("content").asString("").startsWith("发布测试")
                    ? proposals.poll() : null;
            exchange.getResponseHeaders().set("Content-Type","text/event-stream");
            exchange.sendResponseHeaders(200,0);
            try (var out=exchange.getResponseBody()) {
                if (proposal!=null) {
                    var call=Map.of("index",0,"id","notice-"+UUID.randomUUID(),"type","function",
                            "function",Map.of("name","propose_message","arguments",proposal));
                    var event=Map.of("choices",List.of(Map.of("index",0,"finish_reason","tool_calls",
                            "delta",Map.of("tool_calls",List.of(call)))));
                    out.write(("data: "+json.writeValueAsString(event)+"\n\ndata: [DONE]\n\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return;
                }
                out.write("""
                    data: {"choices":[{"index":0,"delta":{"content":"收到"},"finish_reason":null}]}

                    data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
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
                "--LINKMIND_CUSTOM_CONTEXT_WINDOW=131072","--LINKMIND_CUSTOM_MAX_OUTPUT=16384","--LINKMIND_TELEGRAM_OWNER=replay-a",
                "--TELEGRAM_BOT_TOKEN="+token,"--linkmind.web.origin="+origin)) {
            var bot=context.getBean(Bot.class);
            var channels=context.getBean(ChannelMapper.class);
            request("session",Map.of("username","replay-a","password","test1"));
            assertTrue(request("channel/telegram/local",null).asBoolean());
            JsonNode bound;
            if ("1".equals(System.getenv("LINKMIND_TELEGRAM_UI"))) {
                var ui=new ProcessBuilder("node","../scripts/replay-telegram-ui.mjs",origin).inheritIO().start();
                assertEquals(0,ui.waitFor());
                bound=request("channel?app=telegram",null).path("permissions");
            } else bound=request("channel/telegram/bind",Map.of("local",true));
            var id=UUID.fromString(bound.path("connection").asString());
            assertNotEquals(token,context.getBean(TelegramStore.class).cipher(id));
            var enabled=request("channel/enable?app=telegram",Map.of("application","telegram","connection",id,"version",1,
                    "provider","fixture","model","fixture"));
            assertTrue(enabled.path("enabled").asBoolean());
            bot.update(101,71,"你好");
            await(()->channels.thread("replay-a",id,"71").isPresent());
            var thread=request("channel/inbox?app=telegram",null).path("threads").get(0).path("id").asString();
            String code=request("channel/threads/"+thread+"/owner-link",Map.of()).path("code").asString();
            bot.update(102,71,code);
            await(()->channels.ownerLink("replay-a",id).filter(link->link.identifies("71")).isPresent());
            assertFalse(request("channel/threads/"+thread+"/messages",null).toString().contains(code));
            bot.update(103,71,"请答复");
            bot.update(103,71,"请答复");
            await(()->bot.sent.size()>=1);
            await(()->db.queryForObject("SELECT count(*) FROM channel_event WHERE send_state='ACCEPTED'",Integer.class)>0);
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE owner_turn",Integer.class));
            assertEquals(1,bot.sent.size());
            assertEquals(71,bot.sent.getFirst().path("chat_id").asLong());
            var grants=(tools.jackson.databind.node.ObjectNode)request("channel?app=telegram",null).path("permissions");
            request("channel/permissions?app=telegram",grants.put("receiveReplies",true));
            bot.update(105,-99,"旁听");
            bot.update(106,-99,"@LinkBot 请答复");
            await(()->bot.sent.stream().anyMatch(m->m.path("message_thread_id").asInt(0)==66));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE thread_id='-99:66'",Integer.class));
            await(()->channels.groupSpeech("replay-a",id,"-99:66","502").isPresent());
            var follow=json.createObjectNode().put("update_id",107);
            var reply=follow.putObject("message").put("message_id",107).put("date",Instant.now().getEpochSecond())
                    .put("text","继续").put("is_topic_message",true).put("message_thread_id",66);
            reply.putObject("chat").put("id",-99).put("type","supergroup").put("title","群");
            reply.putObject("from").put("id",72).put("is_bot",false).put("first_name","测试");
            var original=reply.putObject("reply_to_message").put("message_id",502)
                    .put("is_topic_message",true).put("message_thread_id",66);
            original.set("chat",reply.get("chat"));
            original.putObject("from").put("id",12345).put("is_bot",true);
            bot.updates.add(follow);
            await(()->db.queryForObject("SELECT count(*) FROM channel_event WHERE trigger_kind='QUOTE' AND NOT verified_owner",Integer.class)==1);
            var edit=json.createObjectNode().put("update_id",108);
            edit.set("edited_message",reply.deepCopy().put("text","修改"));
            bot.updates.add(edit);
            await(()->context.getBean(TelegramStore.class).message(id,"-99:66",107)==null);
            var control="channel/telegram/threads/"+thread+"/actions";
            var revision=request(control+"/control",null).path("status").path("control").path("revision").asLong();
            assertEquals("ACCEPTED",request(control,Map.of("kind","TEXT","target",thread,"confirmed",true,
                    "text","手动","id",UUID.randomUUID(),"revision",revision)).path("state").asString());
            var publishing=(tools.jackson.databind.node.ObjectNode)request("channel?app=telegram",null).path("permissions");
            request("channel/permissions?app=telegram",publishing.put("canInitiate",true).put("directSend",true));
            var main=request("conversations/main",Map.of()).path("id").asString();
            var target=channels.thread("replay-a",id,"-99:66").orElseThrow().conversationId();
            var notices=context.getBean(NoticeService.class);
            for (String mode:List.of("SEND","EXACT")) {
                String material="**周六**\n\n下午三点集合。";
                proposals.add(json.createObjectNode().put("target",target.toString()).put("mode",mode)
                        .put("material",material).put("review",false).putNull("replyTo")
                        .set("mentions",json.createArrayNode()).toString());
                var turn=request("conversations/"+main+"/turns",Map.of("clientMessageId",UUID.randomUUID(),
                        "provider","fixture","model","fixture","text","发布测试 "+mode)).path("turnId").asString();
                var expected=mode.equals("SEND") ? "周六\n\n下午三点集合。" : material;
                await(()->db.queryForObject("SELECT count(*) FROM conversation_notice n JOIN conversation_message m ON m.id=n.reply_id "+
                        "WHERE n.state='ACCEPTED' AND n.source_turn=? AND n.dispatch_payload->>'text'=? AND m.text=? AND m.conversation_id=?",
                        Integer.class,UUID.fromString(turn),expected,expected,target)==1);
                var notice=db.queryForObject("SELECT id FROM conversation_notice WHERE source_turn=?",UUID.class,UUID.fromString(turn));
                notices.receipt(notice,new DeliveryReceipt("ACCEPTED",null,null,null));
                assertEquals(1,db.queryForObject("SELECT count(*) FROM conversation_message WHERE conversation_id=? AND role='assistant' AND text=?",
                        Integer.class,target,expected));
                assertEquals(1,bot.sent.stream().filter(m->m.path("chat_id").asLong()==-99 &&
                        m.path("message_thread_id").asInt(0)==66 && expected.equals(m.path("text").asString())).count());
            }
            assertEquals(0,db.queryForObject("SELECT count(*) FROM notice_attempt",Integer.class));

            // A pending v2 proposal holds composition instructions, never a publishable body.
            proposals.add(json.createObjectNode().put("target",target.toString()).put("mode","SEND")
                    .put("material","请代拟通知").put("review",true).putNull("replyTo")
                    .set("mentions",json.createArrayNode()).toString());
            var old=UUID.fromString(request("conversations/"+main+"/turns",Map.of("clientMessageId",UUID.randomUUID(),
                    "provider","fixture","model","fixture","text","发布测试 旧委托")).path("turnId").asString());
            await(()->db.queryForObject("SELECT count(*) FROM conversation_turn WHERE id=? AND state='COMPLETED'",Integer.class,old)==1);
            assertEquals(1,db.update("UPDATE conversation_tool_call SET definition_version=2 WHERE turn_id=? AND tool='propose_message'",old));
            var legacy=db.queryForMap("SELECT id,version FROM conversation_notice WHERE source_turn=? AND state='REVIEW'",old);
            var result=notices.review("replay-a",(UUID)legacy.get("id"),
                    new NoticeService.Action(((Number)legacy.get("version")).longValue(),"APPROVE",null));
            assertEquals("CANCELLED",result.state());
            assertNull(result.targetTurn());
            assertTrue(bot.sent.stream().noneMatch(m->"请代拟通知".equals(m.path("text").asString())));

            var p=request("channel?app=telegram",null).path("permissions");
            var off=request("channel/disable?app=telegram",Map.of("connection",id,"version",p.path("version")));
            request("channel/telegram/unbind",Map.of("connection",id,"version",off.path("permissions").path("version")));
            assertTrue(channels.application("replay-a","telegram").isEmpty());
        } finally {
            model.stop(0);
            db.execute("DROP SCHEMA "+schema+" CASCADE");
        }
    }
}
