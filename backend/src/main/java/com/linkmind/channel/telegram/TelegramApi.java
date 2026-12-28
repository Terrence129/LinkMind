package com.linkmind.channel.telegram;

import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.connector.oauth.ConnectorVault;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import com.linkmind.media.MediaMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
class TelegramApi {
    private final TelegramStore store;
    private final ConnectorVault vault;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    TelegramApi(TelegramStore store,ConnectorVault vault,ObjectMapper json) {
        this.store=store;
        this.vault=vault;
        this.json=json;
    }

    static class Failure extends RuntimeException {
        final int code,delay;
        Failure(int code,int delay) {
            this.code=code;
            this.delay=delay;
        }
    }

    static String context(Connection c) {
        return "telegram:"+c.id()+":"+c.ownerId()+":"+c.accountId();
    }

    JsonNode call(Connection c,String method,Object data) {
        return request(vault.open(context(c),store.cipher(c.id())),method,data);
    }

    // The credential is part of the URL. Never propagate transport exceptions or remote diagnostics.
    JsonNode request(String token,String method,Object data) {
        if (token==null || !token.matches("[1-9][0-9]{0,18}:[A-Za-z0-9_-]{20,128}")) throw new Failure(401,60);
        var request=HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot"+token+"/"+method))
                .header("Content-Type","application/json").timeout(Duration.ofSeconds(22))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(data))).build();
        return execute(request);
    }

    byte[] download(Connection c,String file,int limit) {
        var info=call(c,"getFile",Map.of("file_id",file));
        String path=info.path("file_path").asString("");
        if (!path.matches("[a-zA-Z0-9_-]+/[a-zA-Z0-9_-]+[.][a-zA-Z0-9]+")
                || info.path("file_size").asLong(0)>limit) throw new Failure(400,0);
        String token=vault.open(context(c),store.cipher(c.id()));
        var request=HttpRequest.newBuilder(URI.create("https://api.telegram.org/file/bot"+token+"/"+path))
                .timeout(Duration.ofSeconds(20)).GET().build();
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());
            try (var stream=response.body()) {
                if (response.statusCode()!=200) throw new Failure(response.statusCode(),0);
                byte[] bytes=stream.readNBytes(limit+1);
                if (bytes.length==0 || bytes.length>limit) throw new Failure(400,0);
                return bytes;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure(0,5);
        } catch (IOException unavailable) { throw new Failure(0,5); }
    }

    static String field(MediaMapper.Artifact file) {
        return switch (file.kind()) {
            case "png","jpeg" -> file.payload().length<=10*1024*1024?"photo":"document";
            case "mp4" -> "video";
            case "mp3","m4a" -> "audio";
            default -> "document";
        };
    }

    // One native message carries both the attachment and its caption.
    JsonNode upload(Connection c,ObjectNode body,MediaMapper.Artifact artifact) {
        var field=field(artifact);
        var method="send"+Character.toUpperCase(field.charAt(0))+field.substring(1);
        String mime=com.linkmind.media.MediaFormat.detect(artifact.payload(),artifact.name(),"");
        return multipart(c,body,method,field,artifact.name(),mime,artifact.payload());
    }

    JsonNode voice(Connection c,ObjectNode body,byte[] audio) {
        return multipart(c,body,"sendVoice","voice","voice.ogg","audio/ogg",audio);
    }

    private JsonNode multipart(Connection c,ObjectNode body,String method,String fieldName,String name,String mime,byte[] data) {
        String token=vault.open(context(c),store.cipher(c.id()));
        String boundary="LinkMind"+UUID.randomUUID();
        StringBuilder fields=new StringBuilder();
        for (var entry:body.properties()) {
            String field=switch (entry.getKey()) {
                case "text" -> "caption";
                case "entities" -> "caption_entities";
                default -> entry.getKey();
            };
            fields.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"")
                    .append(field).append("\"\r\n\r\n")
                    .append(entry.getValue().isString()?entry.getValue().asString():entry.getValue().toString()).append("\r\n");
        }
        fields.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"")
                .append(fieldName).append("\"; filename=\"")
                .append(name.replaceAll("[^\\p{L}\\p{N} _.-]","_")).append("\"\r\nContent-Type: ")
                .append(mime).append("\r\n\r\n");
        var payload=HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(fields.toString()),
                HttpRequest.BodyPublishers.ofByteArray(data),HttpRequest.BodyPublishers.ofString("\r\n--"+boundary+"--\r\n"));
        return execute(HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot"+token+"/"+method))
                .timeout(Duration.ofSeconds(35)).header("Content-Type","multipart/form-data; boundary="+boundary)
                .POST(payload).build());
    }

    JsonNode execute(HttpRequest request) {
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofString());
            JsonNode body=json.readTree(response.body());
            if (response.statusCode()==200 && body.path("ok").asBoolean(false) && body.hasNonNull("result"))
                return body.get("result");
            throw new Failure(body.path("error_code").asInt(response.statusCode()),
                    Math.max(5,body.path("parameters").path("retry_after").asInt(10)));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure(0,5);
        } catch (IOException | tools.jackson.core.JacksonException unavailable) {
            throw new Failure(0,5);
        }
    }

    JsonNode identify(String token) {
        var me=request(token,"getMe",Map.of());
        if (!me.path("is_bot").asBoolean(false) || me.path("id").asLong(0)<=0
                || !token.startsWith(me.path("id").asString()+":") || me.path("username").asString("").isBlank())
            throw new Failure(401,60);
        if (!request(token,"getWebhookInfo",Map.of()).path("url").asString("unknown").isEmpty())
            throw new Failure(409,30);
        return me;
    }
}
