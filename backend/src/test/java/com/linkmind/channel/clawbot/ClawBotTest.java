package com.linkmind.channel.clawbot;

import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.media.MediaMapper.Artifact;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ClawBotTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test void loginUsesOnlyTheSelectedWeixinOriginAndNoBotCredential() {
        var api=new ClawBotApi(json,null) {
            @Override JsonNode execute(HttpRequest request) {
                assertEquals("GET",request.method());
                assertEquals("https://ilinkai.wechat.com/ilink/bot/get_qrcode_status?qrcode=A%2BB%2F%3D&verify_code=0071",
                        request.uri().toString());
                assertTrue(request.headers().firstValue("Authorization").isEmpty());
                assertTrue(request.headers().firstValue("AuthorizationType").isEmpty());
                assertEquals("bot",request.headers().firstValue("iLink-App-Id").orElseThrow());
                return json.createObjectNode();
            }
        };
        api.status("https://ilinkai.wechat.com/","A+B/=","0071");
        for (var bad:List.of("http://ilinkai.weixin.qq.com","https://ilinkai.weixin.qq.com.example.org",
                "https://ilinkai.wechat.com/@host","https://other@ilinkai.wechat.com","https://localhost:8843"))
            assertThrows(ClawBotApi.Failure.class,()->api.status(bad,"abc",null));
    }

    @Test void explicitPlatformErrorsAndInvalidCodesCannotCountAsSuccess() {
        var result=json.createObjectNode().put("ret",0);
        assertEquals(0,ClawBotApi.error(result));
        assertEquals(-14,ClawBotApi.error(result.put("errcode",-14)));
        assertEquals(-14,ClawBotApi.error(result.put("ret",-14).put("errcode",1)));
        assertThrows(ClawBotApi.Failure.class,()->ClawBotApi.error(result.put("ret","invalid")));
    }

    @Test void uploadsRoundTripWithScopedCdnReferencesAndRecheckGrants() {
        var active=new AtomicBoolean(true);
        var api=new ClawBotApi(json,null) {
            @Override JsonNode call(Connection c,ClawBotStore.Account a,String method,ObjectNode request) {
                assertEquals("getuploadurl",method);
                assertEquals("peer",request.path("to_user_id").asString());
                assertEquals(32,request.path("filesize").asInt());
                assertEquals(32,request.path("aeskey").asString().length());
                return json.createObjectNode().put("upload_param","a+b/c");
            }
        };
        var raw=new byte[16];
        var media=new ClawBotMedia(api,json) {
            byte[] encrypted;
            @Override String upload(URI uri,byte[] data) {
                assertTrue(active.get());
                assertTrue(uri.toString().startsWith("https://novac2c.cdn.weixin.qq.com/c2c/upload?encrypted_query_param=a%2Bb%2Fc&filekey="));
                assertEquals(32,data.length);
                encrypted=data;
                return "temporary/ref";
            }
            @Override byte[] download(URI uri) {
                assertEquals("https://novac2c.cdn.weixin.qq.com/c2c/download?encrypted_query_param=temporary%2Fref",uri.toString());
                return encrypted;
            }
        };
        var account=new ClawBotStore.Account("peer",ClawBotApi.ORIGIN,null,null,null);
        var image=new Artifact("photo.png","png",raw);
        var item=media.prepare(null,account,image,active::get);
        assertEquals(2,item.path("type").asInt());
        assertArrayEquals(raw,media.bytes(item.path("image_item")));
        var video=media.prepare(null,account,new Artifact("movie.mp4","mp4",raw),active::get);
        assertEquals("video",ClawBotMedia.part(video).display().type());
        assertArrayEquals(raw,media.bytes(ClawBotMedia.part(video).data()));
        var file=media.prepare(null,account,new Artifact("notes.pdf","pdf",raw),active::get);
        assertEquals("notes.pdf",file.path("file_item").path("file_name").asString());
        assertEquals(4,file.path("type").asInt());
        assertNull(media.prepare(null,account,image,()->active.getAndSet(false)));
        assertThrows(IllegalArgumentException.class,()->ClawBotMedia.url("https://evil.invalid/c2c/download","download","unused"));
        assertThrows(IllegalArgumentException.class,()->ClawBotMedia.url("http://novac2c.cdn.weixin.qq.com/","download","unused"));
    }
}
