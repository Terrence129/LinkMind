package com.linkmind.channel.telegram;

import com.linkmind.LinkMindApplication;
import com.linkmind.voice.RecordingCloud;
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
import tools.jackson.databind.node.ObjectNode;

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
        @Bean @Primary RecordingCloud speechFixture() { return new RecordingCloud(); }
        @Bean @Primary Bot bot(TelegramStore store,ConnectorVault vault) { return new Bot(store,vault); }
    }

    static class Bot extends TelegramApi {
        final Queue<JsonNode> updates=new ConcurrentLinkedQueue<>();
        final Queue<JsonNode> entities=new ConcurrentLinkedQueue<>();
        final List<JsonNode> sent=new CopyOnWriteArrayList<>();
        final List<String> recordings=new CopyOnWriteArrayList<>();
        volatile boolean wrongTopic;

        @Override byte[] download(ChannelMapper.Connection c,String file,int limit) {
            if ("fixture-doc".equals(file)) return "Telegram file contents".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals("fixture-photo",file);
            return Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/aZkAAAAASUVORK5CYII=");
        }

        @Override JsonNode execute(HttpRequest request) {
            assertTrue(request.uri().getPath().endsWith("/sendVoice"));
            var subscriber=HttpResponse.BodySubscribers.ofByteArray();
            request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
                public void onSubscribe(java.util.concurrent.Flow.Subscription s) { subscriber.onSubscribe(s); }
                public void onNext(java.nio.ByteBuffer bytes) { subscriber.onNext(List.of(bytes)); }
                public void onError(Throwable e) { subscriber.onError(e); }
                public void onComplete() { subscriber.onComplete(); }
            });
            String form=new String(subscriber.getBody().toCompletableFuture().join(),java.nio.charset.StandardCharsets.ISO_8859_1);
            recordings.add(form);
            var response=json.createObjectNode().put("date",Instant.now().getEpochSecond()).put("message_id",800+recordings.size());
            response.putObject("from").put("id",12345);
            response.putObject("chat").put("id",-99).put("type","supergroup");
            response.put("is_topic_message",true).put("message_thread_id",wrongTopic?67:66);
            response.putObject("voice").put("file_id","voice-asset").put("duration",70);
            return response;
        }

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
                    var parsed=entities.poll();
                    if (parsed!=null) result.set("entities",parsed);
                    long chat=body.path("chat_id").asLong();
                    result.putObject("chat").put("id",chat).put("type",chat>0?"private":"supergroup");
                    if (body.has("message_thread_id")) result.put("is_topic_message",true).put("message_thread_id",body.path("message_thread_id").asInt());
                    yield result;
                }
                default -> throw new AssertionError(method);
            };
        }

        void update(int id,long chat,String text) {
            updates.add(incoming(id,chat,text));
        }

        ObjectNode incoming(int id,long chat,String text) {
            var update=json.createObjectNode().put("update_id",id);
            var m=update.putObject("message").put("message_id",id).put("text",text).put("date",Instant.now().getEpochSecond()+1);
            m.putObject("from").put("id",71).put("first_name","测试").put("is_bot",false);
            m.putObject("chat").put("id",chat).put("type",chat>0?"private":"supergroup").put("title","群");
            if (chat<0) {
                m.put("message_thread_id",66).put("is_topic_message",true);
                if (text.startsWith("@LinkBot")) m.putArray("entities").addObject().put("type","mention").put("offset",0).put("length",8);
            }
            return update;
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
        boolean media="1".equals(System.getenv("LINKMIND_TELEGRAM_MEDIA"));
        String modelId=media ? "deepseek-flash" : "fixture";
        String schema="tg_"+UUID.randomUUID().toString().replace("-","");
        String url="jdbc:postgresql://127.0.0.1:"+System.getenv().getOrDefault("LINKMIND_DB_PORT","5432")+"/linkmind_demo?currentSchema="+schema;
        var db=new JdbcTemplate(new DriverManagerDataSource(url,System.getenv().getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                System.getenv().getOrDefault("LINKMIND_DB_PASSWORD","")));
        var model=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var proposals=new ConcurrentLinkedQueue<String>();
        var requests=new CopyOnWriteArrayList<JsonNode>();
        var replies=new ConcurrentLinkedQueue<String>();
        var formats=new ConcurrentLinkedQueue<String>();
        var spokenScripts=new ConcurrentLinkedQueue<String>();
        model.createContext("/",exchange->{
            var request=json.readTree(exchange.getRequestBody());
            // Ignore independent memory extraction calls that can finish after a chat reply.
            if (!request.path("tools").isEmpty()) requests.add(request);
            var input=request.path("messages");
            var last=input.path(input.size()-1);
            String proposal="user".equals(last.path("role").asString("")) && last.path("content").asString("").startsWith("发布测试")
                    ? proposals.poll() : null;
            exchange.getResponseHeaders().set("Content-Type","text/event-stream");
            exchange.sendResponseHeaders(200,0);
            try (var out=exchange.getResponseBody()) {
                var format=request.path("tools").toString().contains("reply_format") ? formats.poll() : null;
                var reply=format==null && request.path("tools").toString().contains("decide_reply") ? replies.poll() : format;
                if (proposal!=null || reply!=null) {
                    var call=Map.of("index",0,"id","call-"+UUID.randomUUID(),"type","function",
                            "function",Map.of("name",format!=null?"reply_format":reply==null?"propose_message":"decide_reply","arguments",reply==null?proposal:reply));
                    var event=Map.of("choices",List.of(Map.of("index",0,"finish_reason","tool_calls",
                            "delta",Map.of("tool_calls",List.of(call)))));
                    out.write(("data: "+json.writeValueAsString(event)+"\n\ndata: [DONE]\n\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return;
                }
                String answer="tool".equals(last.path("role").asString("")) ? spokenScripts.poll() : null;
                out.write("""
                    data: {"choices":[{"index":0,"delta":{"content":"收到"},"finish_reason":null}]}

                    data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.replace("收到",answer==null?"收到":answer).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        model.start();
        int port;
        try (var free=new ServerSocket(0,0,InetAddress.getByName("127.0.0.1"))) { port=free.getLocalPort(); }
        origin="http://127.0.0.1:"+port;
        db.execute("CREATE SCHEMA "+schema);
        try (var context=new SpringApplicationBuilder(LinkMindApplication.class,Fixture.class).profiles("replay").run(
                "--server.port="+port,"--spring.datasource.url="+url,"--linkmind.replay.password-a=test1","--linkmind.replay.password-b=test2",
                "--LINKMIND_CONNECTOR_KEY="+Base64.getEncoder().encodeToString(new byte[32]),"--linkmind.model.primary.id="+modelId,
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
                    "provider","fixture","model",modelId));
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
            var delivery=context.getBean(TelegramDelivery.class);
            var route=channels.connection("replay-a",id).orElseThrow();
            assertEquals("CANCELLED",delivery.sendText(route,UUID.randomUUID(),"71","撤销授权",()->false).state());
            assertEquals("UNKNOWN",delivery.sendText(route,UUID.randomUUID(),"71",null,()->true).state());
            assertEquals(1,bot.sent.size());
            var grants=(tools.jackson.databind.node.ObjectNode)request("channel?app=telegram",null).path("permissions");
            request("channel/permissions?app=telegram",grants.put("receiveReplies",true));
            String handle="@Team"+UUID.randomUUID().toString().substring(0,8)+"Bot";
            var originalText="请跟 "+handle+" 讨论排期";
            String greeting=handle+" 周五方便吗？";
            replies.add(json.writeValueAsString(Map.of("decision","QUOTE","text",greeting)));
            bot.entities.add(json.valueToTree(List.of(Map.of("type","mention","offset",0,"length",handle.length()))));
            var parent=bot.incoming(105,-99,originalText);
            bot.updates.add(parent);
            var mention=bot.incoming(106,-99,"@LinkBot");
            ((ObjectNode)mention.get("message")).set("reply_to_message",parent.get("message"));
            bot.updates.add(mention);
            await(()->bot.sent.stream().anyMatch(m->m.path("message_thread_id").asInt(0)==66));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE thread_id='-99:66'",Integer.class));
            await(()->channels.groupSpeech("replay-a",id,"-99:66","502").isPresent());
            var target=channels.thread("replay-a",id,"-99:66").orElseThrow().conversationId();
            String messages="channel/threads/"+target+"/messages";
            var page=request(messages,null).path("messages");
            assertEquals(greeting,bot.sent.getLast().path("text").asString());
            assertEquals("106",page.get(0).path("quote").path("serverId").asString());
            assertTrue(requests.getLast().path("messages").toString().contains("@username"));
            assertTrue(db.queryForObject("SELECT send_detail FROM channel_event WHERE thread_id='-99:66' AND message_id='106'",String.class).contains(handle));
            var event=channels.message("replay-a",id,"-99:66","106").orElseThrow();
            var calls=request("activity/records/"+event.id(),null).path("tools");
            assertEquals("decide_reply",calls.get(calls.size()-1).path("tool").asString());
            assertFalse(calls.toString().contains(greeting));
            assertFalse(calls.get(calls.size()-1).has("receipt"));
            var preview=page.get(1).path("quote");
            assertEquals("105",preview.path("serverId").asString());
            assertEquals(originalText,preview.path("text").asString());
            assertTrue(requests.getLast().path("messages").toString().contains(originalText));
            assertFalse(requests.getLast().path("tools").toString().contains("connector_search"));
            bot.update(107,-99,"@LinkBot 请用已连接的行情 MCP 补充详情");
            await(()->channels.message("replay-a",id,"-99:66","107").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
            var limited=requests.getLast();
            assertTrue(limited.path("messages").toString().contains("本群未开启本人指令"));
            assertTrue(limited.path("messages").toString().contains("允许本人在本群使用私人助手"));
            assertFalse(limited.path("tools").toString().contains("connector_search"));

            var follow=json.createObjectNode().put("update_id",108);
            var reply=follow.putObject("message").put("message_id",108).put("date",Instant.now().getEpochSecond())
                    .put("text","继续").put("is_topic_message",true).put("message_thread_id",66);
            reply.putObject("chat").put("id",-99).put("type","supergroup").put("title","群");
            reply.putObject("from").put("id",72).put("is_bot",false).put("first_name","测试");
            var original=reply.putObject("reply_to_message").put("message_id",502)
                    .put("is_topic_message",true).put("message_thread_id",66);
            original.set("chat",reply.get("chat"));
            original.putObject("from").put("id",12345).put("is_bot",true);
            bot.updates.add(follow);
            await(()->db.queryForObject("SELECT count(*) FROM channel_event WHERE trigger_kind='QUOTE' AND NOT verified_owner",Integer.class)==1);
            var edit=json.createObjectNode().put("update_id",109);
            edit.set("edited_message",reply.deepCopy().put("text","修改"));
            bot.updates.add(edit);
            var store=context.getBean(TelegramStore.class);
            await(()->store.message(id,"-99:66",108)==null);
            var changed=json.createObjectNode().put("update_id",110);
            changed.set("edited_message",parent.get("message"));
            bot.updates.add(changed);
            await(()->store.message(id,"-99:66",105)==null);
            assertFalse(request(messages,null).toString().contains(originalText));

            var settings=request("channel?app=telegram",null).path("permissions");
            request("channel/resource-access?app=telegram",Map.of("permissions",settings,
                    "access",Map.of("id",target,"history",false,"observeAll",false,"naturalReplies",true,"ownerRequests",true)));
            bot.update(111,-99,"@LinkBot 请看看日程");
            await(()->channels.message("replay-a",id,"-99:66","111").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
            assertTrue(requests.getLast().path("tools").toString().contains("connector_search"));
            assertFalse(requests.getLast().path("messages").toString().contains("本群未开启本人指令"));
            var next=bot.incoming(112,-99,"这份呢？");
            var nextBody=(ObjectNode)next.get("message");
            nextBody.set("reply_to_message",bot.incoming(98,-99,"下周的会议安排").get("message"));
            ((ObjectNode)nextBody.get("from")).put("id",72);
            bot.updates.add(next);
            await(()->channels.message("replay-a",id,"-99:66","112").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
            var continued=channels.message("replay-a",id,"-99:66","112").orElseThrow();
            assertEquals(ChannelMapper.Trigger.FOLLOW_UP,continued.trigger());
            assertNotEquals("98",continued.referenceServerId());
            assertTrue(requests.getLast().path("messages").toString().contains("下周的会议安排"));
            assertFalse(requests.getLast().path("tools").toString().contains("connector_search"));
            assertFalse(requests.getLast().path("messages").toString().contains("允许本人在本群使用私人助手"));
            if (media) {
                var permissions=(ObjectNode)request("channel?app=telegram",null).path("permissions");
                request("channel/permissions?app=telegram",permissions.put("mediaRead",true));
                assertFalse(channels.access("replay-a",UUID.fromString(thread)).orElseThrow().history());
                var update=bot.incoming(115,71,"");
                var photo=(ObjectNode)update.path("message");
                photo.remove("text");
                photo.put("caption","本轮照片").putArray("photo").addObject().put("file_id","fixture-photo");
                bot.updates.add(update);
                await(()->channels.message("replay-a",id,"71","115").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                var input=requests.getLast().path("messages");
                var current=input.get(input.size()-1).path("content");
                assertTrue(current.toString().contains("本轮照片"));
                assertTrue(current.path(1).at("/image_url/url").asString("").startsWith("data:image/jpeg;base64,"));
                assertFalse(input.toString().contains("fixture-photo"));
                var document=bot.incoming(116,71,"");
                var doc=(ObjectNode)document.path("message");
                doc.remove("text");
                doc.putObject("document").put("file_id","fixture-doc").put("file_name","notes.txt").put("mime_type","text/plain");
                bot.updates.add(document);
                await(()->channels.message("replay-a",id,"71","116").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                var latest=requests.getLast().path("messages").toString();
                assertTrue(latest.contains("Telegram file contents"));
                assertFalse(latest.contains("fixture-doc") || latest.contains("data:image/"));
                var list=request("channel/threads/"+thread+"/messages",null).path("messages").toString();
                assertTrue(list.contains("notes.txt"));
                assertFalse(list.contains("fixture-doc"));
            }

            var control="channel/telegram/threads/"+thread+"/actions";
            var revision=request(control+"/control",null).path("status").path("control").path("revision").asLong();
            assertEquals("ACCEPTED",request(control,Map.of("kind","TEXT","target",thread,"confirmed",true,
                    "text","手动","id",UUID.randomUUID(),"revision",revision)).path("state").asString());
            var publishing=(tools.jackson.databind.node.ObjectNode)request("channel?app=telegram",null).path("permissions");
            request("channel/permissions?app=telegram",publishing.put("canInitiate",true).put("directSend",true));
            var main=request("conversations/main",Map.of()).path("id").asString();
            var notices=context.getBean(NoticeService.class);
            for (String mode:List.of("SEND","EXACT")) {
                String material="**周六**\n\n下午三点集合。";
                proposals.add(json.createObjectNode().put("target",target.toString()).put("mode",mode)
                        .put("material",material).put("review",false).putNull("replyTo")
                        .set("mentions",json.createArrayNode()).toString());
                var turn=request("conversations/"+main+"/turns",Map.of("clientMessageId",UUID.randomUUID(),
                        "provider","fixture","model",modelId,"text","发布测试 "+mode)).path("turnId").asString();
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
                    "provider","fixture","model",modelId,"text","发布测试 旧委托")).path("turnId").asString());
            await(()->db.queryForObject("SELECT count(*) FROM conversation_turn WHERE id=? AND state='COMPLETED'",Integer.class,old)==1);
            assertEquals(1,db.update("UPDATE conversation_tool_call SET definition_version=2 WHERE turn_id=? AND tool='propose_message'",old));
            var legacy=db.queryForMap("SELECT id,version FROM conversation_notice WHERE source_turn=? AND state='REVIEW'",old);
            var result=notices.review("replay-a",(UUID)legacy.get("id"),
                    new NoticeService.Action(((Number)legacy.get("version")).longValue(),"APPROVE",null));
            assertEquals("CANCELLED",result.state());
            assertNull(result.targetTurn());
            assertTrue(bot.sent.stream().noneMatch(m->"请代拟通知".equals(m.path("text").asString())));

            if ("1".equals(System.getenv("LINKMIND_TELEGRAM_VOICE"))) {
                var cloud=context.getBean(RecordingCloud.class);
                request("voice/settings",Map.of("enabled",true,"mode","AUTO","scope","global"));
                int sent=bot.sent.size();
                String script="今日天氣幾好。".repeat(138)+"多謝。";
                String format=json.writeValueAsString(Map.of("mode","VOICE","textCopy","OMIT","allowSplit",false,
                        "dialect","广东话","tone","平稳播报"));
                formats.add(format);
                spokenScripts.add(script);
                var readAloud=bot.incoming(120,-99,"@LinkBot 請讀出嚟");
                ((ObjectNode)readAloud.at("/message/from")).put("id",72);
                bot.updates.add(readAloud);
                await(()->channels.message("replay-a",id,"-99:66","120").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                assertEquals(script,String.join("",cloud.scripts));
                assertEquals(List.of("广东话","广东话"),cloud.dialects);
                assertEquals(1,bot.recordings.size());
                String form=bot.recordings.getFirst();
                assertTrue(form.contains("name=\"voice\"; filename=\"voice.ogg\"\r\nContent-Type: audio/ogg\r\n\r\nOggS"));
                assertTrue(form.contains("OpusHead"));
                assertTrue(form.contains("name=\"chat_id\"\r\n\r\n-99\r\n"));
                assertTrue(form.contains("name=\"message_thread_id\"\r\n\r\n66\r\n"));

                assertFalse(form.contains("name=\"caption\""));
                assertEquals(sent,bot.sent.size());
                var outgoing=store.message(id,"-99:66",801);
                assertEquals("ogg",outgoing.media());
                assertEquals("voice-asset",outgoing.file());
                assertEquals(script,outgoing.text());
                assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_voice_part WHERE state='ACCEPTED' AND evidence->>'verified'='1'",Integer.class));

                cloud.fail=true;
                formats.add(format);
                bot.update(121,-99,"@LinkBot 語音測試");
                await(()->channels.message("replay-a",id,"-99:66","121").filter(e->"FAILED".equals(e.sendState())).isPresent());
                assertEquals(sent,bot.sent.size());
                assertEquals(1,bot.recordings.size());

                cloud.fail=false;
                formats.add(format.replace("OMIT","EXPLICITLY_REQUESTED"));
                bot.update(122,-99,"@LinkBot 語音及文字");
                await(()->channels.message("replay-a",id,"-99:66","122").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                assertEquals(2,bot.recordings.size());
                assertEquals(sent+1,bot.sent.size());
                assertEquals("收到",bot.sent.getLast().path("text").asString());

                bot.wrongTopic=true;
                formats.add(format.replace("OMIT","EXPLICITLY_REQUESTED"));
                bot.update(123,-99,"@LinkBot 再一次");
                await(()->channels.message("replay-a",id,"-99:66","123").filter(e->"UNKNOWN".equals(e.sendState())).isPresent());
                assertEquals(3,bot.recordings.size());
                assertNull(store.message(id,"-99:66",803));
                var unknown=channels.message("replay-a",id,"-99:66","123").orElseThrow();
                assertEquals(List.of("UNKNOWN","CANCELLED"),db.queryForList(
                        "SELECT state FROM channel_voice_part WHERE operation_id=? ORDER BY part",String.class,unknown.id()));
                db.update("UPDATE channel_event SET checked_at=NULL WHERE id=?",unknown.id());
                context.getBean(TelegramDelivery.class).run(channels.connection("replay-a",id).orElseThrow());
                assertEquals(3,bot.recordings.size());
                assertEquals(sent+1,bot.sent.size());
            }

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
