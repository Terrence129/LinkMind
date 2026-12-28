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
        @Bean @Primary ClawBotMedia fixtureMedia(Bot bot) {
            return new ClawBotMedia(bot,json) {
                @Override String upload(URI uri,byte[] bytes) {
                    assertEquals("/c2c/upload",uri.getPath());
                    bot.files.put("/c2c/download",bytes);
                    return "fixture";
                }
                @Override byte[] download(URI uri) {
                    assertEquals("novac2c.cdn.weixin.qq.com",uri.getHost());
                    bot.downloads.add(uri.getPath());
                    return Objects.requireNonNull(bot.files.get(uri.getPath()));
                }
            };
        }
        @Bean @Primary Bot bot(ConnectorVault vault) { return new Bot(vault); }
    }

    static class Bot extends ClawBotApi {
        final Queue<List<JsonNode>> updates=new ConcurrentLinkedQueue<>();
        final List<JsonNode> sent=new CopyOnWriteArrayList<>();
        final List<String> downloads=new CopyOnWriteArrayList<>();
        final Map<String,byte[]> files=new ConcurrentHashMap<>();
        void media(ObjectNode msg,int type,String key,String path,String name,byte[] bytes) {
            files.put("/media-handle/"+path,bytes);
            var part=((tools.jackson.databind.node.ArrayNode)msg.get("item_list")).addObject().put("type",type).putObject(key);
            if (name!=null) part.put("file_name",name);
            part.putObject("media").put("full_url","https://novac2c.cdn.weixin.qq.com/media-handle/"+path);
        }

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
            if (uri.getPath().endsWith("/getuploadurl")) return result.put("upload_param","fixture");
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

    private HttpResponse<byte[]> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(origin+"/api/"+path)).build(),HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<String> upload(String control,UUID id,long revision) throws Exception {
        StringBuilder data=new StringBuilder();
        Map.of("revision",Long.toString(revision),"confirmed","true","id",id.toString()).forEach((field,value)->
                data.append("--test\r\nContent-Disposition: form-data; name=\"").append(field).append("\"\r\n\r\n").append(value).append("\r\n"));
        data.append("--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sample.txt\"\r\nContent-Type: text/plain\r\n\r\nsample\r\n--test--\r\n");
        return http.send(HttpRequest.newBuilder(URI.create(origin+"/api/"+control+"/file")).header("Origin",origin)
                .header("Content-Type","multipart/form-data; boundary=test").POST(HttpRequest.BodyPublishers.ofString(data.toString()))
                .build(),HttpResponse.BodyHandlers.ofString());
    }

    private byte[] recording(boolean video) throws Exception {
        var command=new ArrayList<>(List.of("docker","run","--rm","--network=none","--entrypoint=python",
                com.linkmind.media.MediaWorker.IMAGE,"-c"));
        if (video) command.addAll(List.of(
                "import subprocess,sys,imageio_ffmpeg; subprocess.run([imageio_ffmpeg.get_ffmpeg_exe(),*sys.argv[1:]],check=True)",
                "-loglevel","error","-f","lavfi","-i","color=red:size=48x48:rate=2","-t","1",
                "-movflags","frag_keyframe+empty_moov","-f","mp4","pipe:1"));
        else command.add("import io,pysilk,sys; b=io.BytesIO(); pysilk.encode(io.BytesIO(bytes(32000)),b,16000,24000); sys.stdout.buffer.write(b.getvalue())");
        var child=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        byte[] bytes=child.getInputStream().readAllBytes();
        assertEquals(0,child.waitFor());
        return bytes;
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
        var inputs=new CopyOnWriteArrayList<JsonNode>();
        var reads=new ConcurrentLinkedQueue<String>();
        model.createContext("/",exchange->{
            var request=json.readTree(exchange.getRequestBody());
            if (!request.path("tools").isEmpty()) inputs.add(request.path("messages"));
            exchange.getResponseHeaders().set("Content-Type","text/event-stream");
            exchange.sendResponseHeaders(200,0);
            try (var out=exchange.getResponseBody()) {
                var args=request.path("tools").toString().contains("read_channel") ? reads.poll() : null;
                if (args!=null) {
                    var call=Map.of("index",0,"id","call-"+UUID.randomUUID(),"type","function",
                            "function",Map.of("name","read_channel","arguments",args));
                    var event=Map.of("choices",List.of(Map.of("index",0,"finish_reason","tool_calls",
                            "delta",Map.of("tool_calls",List.of(call)))));
                    out.write(("data: "+json.writeValueAsString(event)+"\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
                    return;
                }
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
                "--LINKMIND_CONNECTOR_KEY="+Base64.getEncoder().encodeToString(new byte[32]),"--linkmind.model.primary.id=deepseek-flash",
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
                    "provider","fixture","model","deepseek-flash"));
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
            var png=new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(48,32,1),"png",png);
            bot.media(incoming,2,"image_item","photo",null,png.toByteArray());
            bot.media(incoming,2,"image_item","second",null,png.toByteArray());
            bot.updates.add(List.of(incoming,incoming));
            await(()->db.queryForObject("SELECT count(*) FROM channel_event WHERE send_state='ACCEPTED'",Integer.class)>0);
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE owner_turn",Integer.class));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM conversation_turn WHERE entry='MAIN'",Integer.class));
            assertEquals(1,bot.sent.size());
            assertEquals("context--2",bot.sent.getFirst().path("context_token").asString());
            assertEquals("收到",bot.sent.getFirst().path("item_list").get(0).path("text_item").path("text").asString());
            var row=store.message(id,Long.toUnsignedString(-2));
            assertNotEquals("context--2",row.context());
            assertFalse(row.media().contains("media-handle"));
            assertEquals(1,db.queryForObject("SELECT count(*) FROM channel_event WHERE image_cursor IS NOT NULL",Integer.class));
            assertFalse(store.account(id).cursor().startsWith("cursor-"));
            var page=request("channel/threads/"+thread+"/messages",null).toString();
            assertTrue(page.contains("收到") && page.contains("请答复") && !page.contains(code) && !page.contains("media-handle"));
            var messages=inputs.getLast();
            assertFalse(messages.toString().contains("media-handle"));
            var input=messages.get(messages.size()-1).path("content");
            for (int i:List.of(1,2)) assertTrue(input.path(i).at("/image_url/url").asString("").startsWith("data:image/jpeg;base64,"),input.toString());
            String photo="channel/threads/"+thread+"/attachment?message="+row.id()+"&revision="+row.seq();
            var preview=get(photo+"&preview=true");
            assertEquals(200,preview.statusCode());
            assertEquals("image/png",preview.headers().firstValue("Content-Type").orElseThrow());
            assertArrayEquals(png.toByteArray(),preview.body());
            assertEquals(404,get(photo+"&index=2").statusCode());
            assertEquals(404,get(photo+"9").statusCode());
            if ("1".equals(System.getenv("LINKMIND_CLAWBOT_MEDIA"))) {
                var mixed=bot.message(23,"查看附件");
                bot.media(mixed,4,"file_item","notes","记录.txt","本轮文档内容".getBytes(StandardCharsets.UTF_8));
                bot.media(mixed,3,"voice_item","voice",null,recording(false));
                bot.media(mixed,5,"video_item","video",null,recording(true));
                // A second step asks for a different range. Only that file may be fetched again.
                var select=json.createObjectNode().put("thread",thread).put("kind","MEDIA").put("message","23")
                        .put("offset",0).put("attachment",0);
                reads.add(select.deepCopy().put("offset",1).toString());
                bot.downloads.clear();
                int startMixed=inputs.size();
                bot.updates.add(List.of(mixed));
                await(()->db.queryForObject("SELECT count(*) FROM channel_event WHERE attachment_cursor IS NOT NULL AND send_state='ACCEPTED'",Integer.class)>0);
                assertEquals(2,inputs.size()-startMixed);
                assertEquals(List.of("/media-handle/notes","/media-handle/voice","/media-handle/video","/media-handle/notes"),bot.downloads);
                var batch=inputs.get(startMixed);
                String contents=batch.get(batch.size()-1).path("content").toString();
                assertTrue(contents.contains("本轮文档内容") && contents.contains("NOT_TRANSCRIBED")
                        && contents.contains("frameSeconds") && contents.contains("data:image/jpeg;base64,"),contents);
                assertFalse(contents.contains("media-handle"));
                if ("1".equals(System.getenv("LINKMIND_CLAWBOT_UI"))) {
                    var ui=new ProcessBuilder("node","../scripts/replay-clawbot-ui.mjs",origin,thread).inheritIO().start();
                    assertEquals(0,ui.waitFor());
                }
                // Receiving a file does not authorize a historical read, even with a known message ID.
                var lookup=json.createObjectNode().putNull("thread").put("kind","MESSAGES").put("offset",0)
                        .put("search","记录.txt");
                reads.add(select.toString());
                bot.updates.add(List.of(bot.message(24,"上个文档")));
                await(()->channels.message("replay-a",id,peer,"24").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                assertEquals(1,db.queryForObject("SELECT count(*) FROM conversation_tool_call WHERE tool='read_channel' AND state='SKIPPED'",Integer.class));
                assertFalse(inputs.getLast().toString().contains("本轮文档内容"));
                var prior=request("channel/resource-access?app=clawbot",Map.of("permissions",allowed,
                        "access",Map.of("id",thread,"history",true,"observeAll",false))).path("permissions");
                bot.downloads.clear();
                int start=inputs.size();
                reads.add(lookup.toString());
                reads.add(select.toString());
                bot.updates.add(List.of(bot.message(25,"按需查阅上个文档")));
                await(()->channels.message("replay-a",id,peer,"25").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                assertEquals(List.of("/media-handle/notes"),bot.downloads);
                assertEquals(3,db.queryForObject("SELECT count(*) FROM conversation_tool_call WHERE tool='read_channel' AND state='SUCCEEDED'",Integer.class));
                assertFalse(inputs.get(start).toString().contains("本轮文档内容"));
                assertTrue(inputs.get(start+1).toString().contains("记录.txt"));
                assertFalse(inputs.get(start+1).toString().contains("本轮文档内容"));
                var selected=inputs.getLast().toString();
                assertTrue(selected.contains("本轮文档内容"));
                assertFalse(selected.contains("frameSeconds") || selected.contains("data:image/") || selected.contains("media-handle"));
                request("channel/resource-access?app=clawbot",Map.of("permissions",prior,
                        "access",Map.of("id",thread,"history",false,"observeAll",false)));
                reads.add(select.toString());
                bot.updates.add(List.of(bot.message(26,"再读一次")));
                await(()->channels.message("replay-a",id,peer,"26").filter(e->"ACCEPTED".equals(e.sendState())).isPresent());
                assertEquals(2,db.queryForObject("SELECT count(*) FROM conversation_tool_call WHERE tool='read_channel' AND state='SKIPPED'",Integer.class));
                assertFalse(inputs.getLast().toString().contains("本轮文档内容"));
            }
            int sent=bot.sent.size();
            var route=channels.connection("replay-a",id).orElseThrow();
            var delivery=context.getBean(ClawBotDelivery.class);
            assertEquals("CANCELLED",delivery.sendText(route,UUID.randomUUID(),peer,"过期",()->false).state());
            assertEquals("CANCELLED",delivery.sendText(route,UUID.randomUUID(),"other","越权",()->true).state());
            bot.noReceipt=true;
            var op=UUID.randomUUID();
            assertEquals("UNKNOWN",delivery.sendText(route,op,peer,"核对",()->true).state());
            assertEquals("UNKNOWN",delivery.sendText(route,op,peer,null,()->true).state());
            assertEquals(sent+1,bot.sent.size());
            bot.noReceipt=false;
            var control="channel/clawbot/threads/"+thread+"/actions";
            var revision=request(control+"/control",null).path("status").path("control").path("revision").asLong();
            var manual=UUID.randomUUID();
            assertEquals("ACCEPTED",request(control,Map.of("kind","TEXT","target",thread,"confirmed",true,
                    "text","手动","id",manual,"revision",revision)).path("state").asString());
            assertEquals("ACCEPTED",delivery.sendText(route,manual,peer,null,()->true).state());
            assertEquals(sent+2,bot.sent.size());
            var panel=request(control+"/control",null);
            assertEquals(ClawBotMedia.MAX,panel.path("fileLimit").asInt());
            long version=panel.at("/status/control/revision").asLong();
            var file=UUID.randomUUID();
            var uploaded=upload(control,file,version);
            assertEquals(200,uploaded.statusCode(),uploaded.body());
            assertEquals("ACCEPTED",json.readTree(uploaded.body()).path("state").asString());
            assertEquals(409,upload(control,file,version).statusCode());
            assertEquals(sent+3,bot.sent.size());
            var stored=store.message(id,store.receipt(id,file.toString()));
            assertTrue(stored.outgoing());
            assertArrayEquals("sample".getBytes(StandardCharsets.UTF_8),
                    get("channel/threads/"+thread+"/attachment?message="+stored.id()+"&revision="+stored.seq()).body());
            // Before V188 an existing photo was sealed as a single image_item.
            var priorImage=incoming.path("item_list").get(1).path("image_item");
            var legacy=context.getBean(ConnectorVault.class).seal(ClawBotApi.key(route)+":"+row.id()+":image",priorImage.toString());
            db.update("UPDATE clawbot_message SET media_cipher=? WHERE connection_id=? AND message_id=?",legacy,id,row.id());
            assertArrayEquals(png.toByteArray(),get(photo+"&preview=true").body());
            bot.updates.add(List.of(incoming.deepCopy().put("delete_time_ms",System.currentTimeMillis())));
            await(()->store.message(id,row.id()).media()==null);
            assertNull(store.message(id,row.id()).context());
            assertEquals(404,get(photo).statusCode());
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
