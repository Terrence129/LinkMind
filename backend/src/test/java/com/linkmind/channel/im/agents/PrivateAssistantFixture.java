package com.linkmind.channel.im.agents;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** Deterministic local model stream. The test observes actual encoded tool definitions and continuations. */
final class PrivateAssistantFixture implements AutoCloseable {
    private final ObjectMapper json=new ObjectMapper();
    private final HttpServer server;
    private final List<JsonNode> requests=new CopyOnWriteArrayList<>();
    private volatile String room;
    private String base;

    PrivateAssistantFixture() throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/chat/completions",this::respond);
        server.start();
    }

    String url() { return "http://127.0.0.1:"+server.getAddress().getPort()+"/v1/chat/completions"; }
    public void close() { server.stop(0); }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            requests.add(json.readTree(exchange.getRequestBody()));
            int step=requests.size();
            Map<String,Object> delta;
            String reason;
            if (step<=2) {
                var args=json.createObjectNode().put("room",room);
                if (step==1) {
                    args.put("action","MESSAGES").put("offset",0).putNull("before").putNull("message").putNull("attachment");
                } else {
                    args.put("action","MESSAGE").put("epoch",1).put("version",1).put("text","经核对的回复");
                    for (String key:List.of("attachment","peer","scope","expiresAt","task","taskVersion","startAt","endAt","minutes"))
                        args.putNull(key);
                }
                Map<String,String> fn=Map.of("name",step==1?"read_linkmind_im":"linkmind_im_review",
                        "arguments",json.writeValueAsString(args));
                delta=Map.of("tool_calls",List.of(Map.of("id","step-"+step,"index",0,"type","function","function",fn)));
                reason="tool_calls";
            } else {
                delta=Map.of("role","assistant","content","请在 Agent 面板核对草稿。");
                reason="stop";
            }
            var event=Map.of("choices",List.of(Map.of("index",0,"delta",delta,"finish_reason",reason)));
            byte[] bytes=("data: "+json.writeValueAsString(event)+"\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","text/event-stream");
            exchange.sendResponseHeaders(200,bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private final class User implements AutoCloseable {
        final HttpClient client=HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
        final String id;

        User() throws Exception {
            id=send("/session/register","POST",Map.of("username","im_"+UUID.randomUUID().toString().substring(0,8),
                    "password",UUID.randomUUID().toString())).path("owner").asString();
        }

        JsonNode send(String path,String method,Object input) throws Exception {
            HttpRequest.Builder request=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(10))
                    .header("Origin","http://127.0.0.1:5173").header("Content-Type","application/json");
            if (id!=null) request.header("X-LinkMind-Owner",id);
            var body=input==null ? HttpRequest.BodyPublishers.noBody() :
                    HttpRequest.BodyPublishers.ofString(json.writeValueAsString(input));
            var response=client.send(request.method(method,body).build(),HttpResponse.BodyHandlers.ofString());
            assertTrue(response.statusCode()/100==2,path+" failed "+response.statusCode());
            return response.body().isBlank()?json.nullNode():json.readTree(response.body());
        }

        public void close() { client.close(); }
    }

    void exercise(String port) throws Exception {
        base="http://127.0.0.1:"+port+"/api";
        try (var owner=new User();var peer=new User()) {
            owner.send("/im/contacts/"+peer.id,"POST",Map.of("action","REQUEST"));
            peer.send("/im/contacts/"+owner.id,"POST",Map.of("action","ACCEPT"));
            room=owner.send("/im/direct","POST",Map.of("peer",peer.id)).path("id").asString();
            String path="/im/rooms/"+room;
            peer.send(path+"/messages","POST",Map.of("kind","TEXT","epoch",1,"clientId",UUID.randomUUID(),"text","加入前的材料"));
            owner.send(path+"/agents","PUT",Map.of("epoch",1,"version",0,"mode","ACTIVE","media",false));
            peer.send(path+"/messages","POST",Map.of("kind","TEXT","epoch",1,"clientId",UUID.randomUUID(),"text","可读的合成材料"));
            assertTrue(requests.isEmpty());
            var main=owner.send("/conversations/main","POST",null).path("id").asString();
            var id=owner.send("/conversations/"+main+"/turns","POST",Map.of("clientMessageId",UUID.randomUUID(),
                    "provider","fixture","model","fixture","text","请阅读刚收到的消息并起草回复。")).path("turnId").asString();
            String state="QUEUED";
            for (int i=0;i<160;i++) {
                var view=owner.send("/turns/"+id,"GET",null);
                state=view.at("/turn/state").asString();
                if (!Set.of("QUEUED","RUNNING").contains(state)) break;
                Thread.sleep(100);
            }
            assertEquals("COMPLETED",state);
            assertEquals(3,requests.size());
            assertTrue(requests.getFirst().path("tools").toString().contains("read_linkmind_im"));
            assertTrue(requests.get(1).toString().contains("可读的合成材料"));
            assertFalse(requests.get(1).toString().contains("加入前的材料"));
            assertTrue(requests.get(2).toString().contains("PENDING_OWNER_REVIEW"));
            assertEquals(0,peer.send(path+"/agents","GET",null).path("pending").size());
            var draft=owner.send(path+"/agents","GET",null).at("/pending/0/id").asString();
            owner.send(path+"/agents/drafts/"+draft,"POST",Map.of("approve",true));
            var history=peer.send(path+"/messages","GET",null);
            assertEquals(3,history.size());
            assertEquals("AGENT",history.at("/2/senderKind").asString());
            assertEquals("经核对的回复",history.at("/2/text").asString());
            assertEquals(3,requests.size());
        }
    }
}
