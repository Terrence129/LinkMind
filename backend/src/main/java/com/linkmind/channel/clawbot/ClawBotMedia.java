package com.linkmind.channel.clawbot;

import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.media.MediaMapper.Artifact;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;

/** The CDN gets only the scoped upload/download URL, never the iLink bot token. */
@Component
class ClawBotMedia {
    private static final String CDN="https://novac2c.cdn.weixin.qq.com/c2c/";
    static final int MAX=25*1024*1024;
    private static final HexFormat HEX=HexFormat.of();
    private final SecureRandom random=new SecureRandom();
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ClawBotApi api;
    private final ObjectMapper json;

    ClawBotMedia(ClawBotApi api,ObjectMapper json) {
        this.api=api;
        this.json=json;
    }

    static URI url(String full,String path,String param) {
        if (full.isBlank() && param.isBlank()) throw new IllegalArgumentException();
        URI uri=URI.create(full.isBlank()?CDN+path+"?encrypted_query_param="+ClawBotApi.encode(param):full);
        if (!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null || uri.getPort()!=-1 || uri.getFragment()!=null
                || uri.getHost()==null || !uri.getHost().matches("[a-zA-Z0-9-]+[.]cdn[.](weixin[.]qq[.]com|wechat[.]com)"))
            throw new IllegalArgumentException();
        return uri;
    }

    private static byte[] crypt(int mode,byte[] key,byte[] data) throws GeneralSecurityException {
        if (key.length!=16) throw new IllegalArgumentException();
        var cipher=Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(mode,new SecretKeySpec(key,"AES"));
        return cipher.doFinal(data);
    }

    record Part(String kind,String name,JsonNode data,String transcript) {
        com.linkmind.channel.ChannelEndpoint.Attachment display() {
            return com.linkmind.channel.ChannelEndpoint.Attachment.of(kind,name);
        }
    }
    record Bundle(String caption, java.util.List<Part> parts) {}

    static Part part(JsonNode item) {
        String key=switch (item.path("type").asInt(0)) {
            case 2 -> "image_item";
            case 3 -> "voice_item";
            case 4 -> "file_item";
            case 5 -> "video_item";
            default -> "";
        };
        var source=item.path(key);
        if (!(source instanceof ObjectNode object) || !source.path("media").isObject()) return null;
        String name=source.path("file_name").asString("");
        String kind=switch(key) {
            case "image_item" -> "image";
            case "voice_item" -> "audio";
            case "video_item" -> "video";
            default -> com.linkmind.media.MediaFormat.kind(name,"");
        };
        var data=object.deepCopy().retain("media","aeskey");
        String transcript="voice_item".equals(key) ? source.path("text").asString("") : "";
        return new Part(kind,name,data,transcript);
    }

    byte[] bytes(JsonNode item) {
        var media=item.path("media");
        var uri=url(media.path("full_url").asString(""),"download",media.path("encrypt_query_param").asString(""));
        byte[] bytes=download(uri);
        String hex=item.path("aeskey").asString("");
        String encoded=media.path("aes_key").asString("");
        if (hex.isBlank() && encoded.isBlank()) return bytes;
        byte[] key=hex.isBlank()?Base64.getDecoder().decode(encoded):HEX.parseHex(hex);
        if (key.length==32) key=HEX.parseHex(new String(key,StandardCharsets.US_ASCII));
        try { return crypt(Cipher.DECRYPT_MODE,key,bytes); }
        catch (GeneralSecurityException unavailable) { throw new IllegalArgumentException(); }
    }

    byte[] download(URI uri) {
        try {
            var response=http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var stream=response.body()) {
                if (response.statusCode()!=200) throw new IllegalArgumentException();
                var bytes=stream.readNBytes(MAX+17);
                if (bytes.length==0 || bytes.length>MAX+16) throw new IllegalArgumentException();
                return bytes;
            }
        } catch (IOException e) { throw new IllegalArgumentException(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalArgumentException(); }
    }

    ObjectNode prepare(Connection c,ClawBotStore.Account a,Artifact file,BooleanSupplier current) {
        byte[] raw=file.payload(),key=new byte[16],id=new byte[16];
        if (raw.length==0 || raw.length>MAX) throw new IllegalArgumentException();
        random.nextBytes(key);
        random.nextBytes(id);
        String hex=HEX.formatHex(key),filekey=HEX.formatHex(id);
        boolean image="png".equals(file.kind()) || "jpeg".equals(file.kind());
        boolean video="mp4".equals(file.kind());
        try {
            byte[] bytes=crypt(Cipher.ENCRYPT_MODE,key,raw);
            var data=json.createObjectNode().put("filekey",filekey).put("media_type",image?1:video?2:3)
                    .put("to_user_id",a.peer()).put("rawsize",raw.length).put("filesize",bytes.length)
                    .put("rawfilemd5",HEX.formatHex(MessageDigest.getInstance("MD5").digest(raw)))
                    .put("no_need_thumb",true).put("aeskey",hex);
            if (!current.getAsBoolean()) return null;
            var info=api.call(c,a,"getuploadurl",data);
            if (ClawBotApi.error(info)!=0) throw new IllegalArgumentException();
            String full=info.path("upload_full_url").asString("");
            URI target=url(full,"upload",info.path("upload_param").asString(""));
            if (full.isBlank()) target=URI.create(target+"&filekey="+filekey);
            if (!current.getAsBoolean()) return null;
            String param=upload(target,bytes);
            var item=json.createObjectNode().put("type",image?2:video?5:4);
            var content=image?item.putObject("image_item").put("mid_size",bytes.length)
                    :video?item.putObject("video_item").put("video_size",bytes.length)
                    :item.putObject("file_item").put("file_name",file.name()).put("len",Integer.toString(raw.length));
            content.putObject("media").put("encrypt_query_param",param).put("encrypt_type",1)
                    .put("aes_key",Base64.getEncoder().encodeToString(hex.getBytes(StandardCharsets.US_ASCII)));
            return item;
        } catch (GeneralSecurityException e) { throw new IllegalArgumentException(); }
    }

    String upload(URI uri,byte[] bytes) {
        try {
            var response=http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(25))
                    .header("Content-Type","application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build(),HttpResponse.BodyHandlers.discarding());
            if (response.statusCode()!=200) throw new IllegalArgumentException();
            return response.headers().firstValue("x-encrypted-param").filter(v->!v.isBlank()).orElseThrow(IllegalArgumentException::new);
        } catch (IOException e) { throw new IllegalArgumentException(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalArgumentException(); }
    }
}
