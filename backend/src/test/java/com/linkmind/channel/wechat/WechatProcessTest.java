package com.linkmind.channel.wechat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class WechatProcessTest {
    @Test void missingOrCorruptBundleStopsBeforeExecution(@TempDir Path root) {
        assertThrows(IOException.class,()->WechatProcess.extractFile(root,"missing",""));
        assumeTrue(WechatProcess.installed());
        assertThrows(IOException.class,()->WechatProcess.extractFile(root,"ffprobe","wrong"));
        assertFalse(Files.isExecutable(root.resolve("ffprobe")));
    }

    @Test void offlineNativeLifecycle(@TempDir Path root) throws Exception {
        assumeTrue(WechatProcess.installed());
        var json=new ObjectMapper();
        var data=root.resolve("isolated");
        String server,token;
        var first=new WechatProcess(json,root,data,null);
        try(first) {
            server=first.server();
            assertTrue(first.base().startsWith("http://127.0.0.1:"));
            assertTrue(first.get("/accounts").path("items").isEmpty());
            first.call("POST","/accounts",Map.of("id","local-check"),null);
            var grant=first.call("POST","/tokens",Map.of("accounts", List.of("local-check"),
                    "scopes", List.of("read","send","media","read-state"),"name","test"),null);
            token=grant.get("token").asString();
            assertEquals(200,status(first,"/accounts",token));
            assertEquals(403,status(first,"/tokens",token));
            assertEquals(401,status(first,"/accounts","not-a-key"));
            assertThrows(IOException.class,()->new WechatProcess(json,root,data,server));
            assertTrue(first.alive());
        }
        assertFalse(first.alive());
        try(var second=new WechatProcess(json,root,data,server)) {
            assertEquals("local-check",second.get("/accounts").path("items").path(0).path("id").asString());
            assertEquals(401,status(second,"/accounts",token));
            var fresh=second.call("POST","/tokens",Map.of("accounts",List.of("local-check"),
                    "scopes",List.of("read"),"name","check"),null).get("token").asString();
            assertEquals(200,status(second,"/accounts/local-check",fresh));
            assertEquals(404,status(second,"/accounts/local-check/messages/example/red-packet",fresh));
            assertEquals(404,status(second,"/accounts/local-check/transfers",fresh));
        }
        assertThrows(IOException.class,()->new WechatProcess(json,root,data,"different-store"));
        var old=root.resolve("legacy");
        try(var legacy=new WechatProcess(json,root,old,null)) {
            Files.writeString(data.resolve("legacy-root"),old.toRealPath().toString());
            assertThrows(IOException.class,()->new WechatProcess(json,root,data,server));
            assertTrue(legacy.alive());
        }
        try(var migrated=new WechatProcess(json,root,data,server)) {
            assertThrows(IOException.class,()->new WechatProcess(json,root,old,null));
            assertTrue(migrated.alive());
        }
        try(var rollback=new WechatProcess(json,root,old,null)) {
            assertTrue(rollback.alive());
        }
    }

    private int status(WechatProcess host,String path,String token) throws Exception {
        var http=(HttpURLConnection) URI.create(host.base()+path).toURL().openConnection(Proxy.NO_PROXY);
        http.setRequestProperty("Authorization","Bearer "+token);
        http.setReadTimeout(3000);
        try {return http.getResponseCode();} finally {http.disconnect();}
    }
}
