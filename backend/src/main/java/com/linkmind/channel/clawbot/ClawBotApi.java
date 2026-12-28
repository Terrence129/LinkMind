package com.linkmind.channel.clawbot;

import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.connector.oauth.ConnectorVault;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.ThreadLocalRandom;

@Component
class ClawBotApi {
    static final String ORIGIN="https://ilinkai.weixin.qq.com";
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json;
    private final ConnectorVault vault;

    ClawBotApi(ObjectMapper json,ConnectorVault vault) {
        this.json=json;
        this.vault=vault;
    }

    static String key(Connection c) {
        return "clawbot:"+c.ownerId()+":"+c.id()+":"+c.accountId();
    }

    static String origin(String value) {
        // No arbitrary redirects. In particular, a server-selected host receives the bot credential.
        if (!value.matches("https://ilinkai[0-9a-z-]*[.](weixin[.]qq[.]com|wechat[.]com)/?")) throw new Failure(0);
        return "https://"+URI.create(value).getHost();
    }

    static String encode(String s) { return URLEncoder.encode(s,StandardCharsets.UTF_8); }

    private HttpRequest.Builder request(String base,String path,int seconds) {
        return HttpRequest.newBuilder(URI.create(origin(base)+"/ilink/bot/"+path))
                .timeout(Duration.ofSeconds(seconds)).header("iLink-App-Id","bot")
                .header("iLink-App-ClientVersion",Integer.toString(0x02040a));
    }

    private HttpRequest.Builder post(String base,String path,ObjectNode body,int seconds) {
        String uin=Integer.toUnsignedString(ThreadLocalRandom.current().nextInt());
        return request(base,path,seconds).header("Content-Type","application/json")
                .header("AuthorizationType","ilink_bot_token")
                .header("X-WECHAT-UIN",Base64.getEncoder().encodeToString(uin.getBytes(StandardCharsets.US_ASCII)))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    JsonNode qr() {
        var body=json.createObjectNode();
        body.putArray("local_token_list");
        return execute(post(ORIGIN,"get_bot_qrcode?bot_type=3",body,12).build());
    }

    JsonNode status(String base,String qr,String pin) {
        var path="get_qrcode_status?qrcode="+encode(qr)+(pin==null?"":"&verify_code="+encode(pin));
        return execute(request(base,path,35).GET().build());
    }

    JsonNode call(Connection c,ClawBotStore.Account account,String method,ObjectNode body) {
        body.putObject("base_info").put("channel_version","2.4.10").put("bot_agent","LinkMind/1");
        String token=vault.open(key(c),account.cipher());
        return execute(post(account.origin(),method,body,method.equals("getupdates")?45:18)
                .header("Authorization","Bearer "+token).build());
    }

    static final class Failure extends RuntimeException {
        final int code;
        Failure(int code) { this.code=code; }
        boolean loginRequired() { return code==-14 || code==401 || code==403; }
    }

    // Never forward an exception containing a QR, PIN, credential or remote error text.
    JsonNode execute(HttpRequest request) {
        try {
            var response=http.send(request,HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()!=200) throw new Failure(response.statusCode());
            var body=json.readTree(response.body());
            if (body==null || !body.isObject()) throw new Failure(0);
            return body;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure(0);
        } catch (IOException | tools.jackson.core.JacksonException e) {
            throw new Failure(0);
        }
    }

    static int error(JsonNode response) {
        int error=code(response,"errcode"), ret=code(response,"ret");
        return error==-14 || ret==-14 ? -14 : error!=0 ? error : ret;
    }

    private static int code(JsonNode response,String field) {
        if (!response.has(field)) return 0;
        try { return Integer.parseInt(response.path(field).asString("")); }
        catch (NumberFormatException invalid) { throw new Failure(0); }
    }
}
