package com.linkmind.connector.finance;

import com.linkmind.connector.protocol.ConnectorHttp;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;

/** https://open.longbridge.com/zh-CN/docs/api/list_quotes. No arbitrary method, host, path or body. */
public final class Longbridge {
    public static final String SERVICE="longbridge.quotes";
    public static final String ENDPOINT="https://openapi.longbridge.com/v1/quote/quotes";
    private static final String HEADERS="authorization;x-api-key;x-timestamp";
    private Longbridge() {}

    public record QuoteKey(String key,String secret,String token) {
        public QuoteKey {
            for (String value : List.of(key,secret,token))
                if (value.isBlank() || value.length()>4096 || !value.chars().allMatch(c->c>=33 && c<=126))
                    throw new IllegalArgumentException("invalid_quote_key");
        }
        @Override public String toString() { return "[quote credential]"; }
    }

    static String body(List<String> symbols) {
        if (symbols.isEmpty() || symbols.size()>500 || new HashSet<>(symbols).size()!=symbols.size()
                || symbols.stream().anyMatch(s->!s.matches("(?:[1-9][0-9]{0,4}[.]HK|[A-Z][A-Z0-9.-]{0,14}[.]US)")))
            throw new IllegalArgumentException("invalid_symbol");
        return SourceReader.JSON.writeValueAsString(Map.of("symbol",symbols));
    }

    static Map<String,String> sign(QuoteKey key,String body,long timestamp) {
        // SHA-1 is only the prescribed content encoding inside the provider's HMAC-SHA256 protocol.
        try {
            var hash=MessageDigest.getInstance("SHA-1");
            var hex=HexFormat.of();
            String canonical="POST|/v1/quote/quotes||authorization:"+key.token+"\nx-api-key:"+key.key
                    +"\nx-timestamp:"+timestamp+"\n|"+HEADERS+"|"+hex.formatHex(hash.digest(bytes(body)));
            String message="HMAC-SHA256|"+hex.formatHex(hash.digest(bytes(canonical)));
            var mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(bytes(key.secret),"HmacSHA256"));
            String signature=hex.formatHex(mac.doFinal(bytes(message)));
            return Map.of("Content-Type","application/json","Authorization",key.token,"X-Api-Key",key.key,
                    "X-Timestamp",Long.toString(timestamp),"X-Api-Signature","HMAC-SHA256 SignedHeaders="+HEADERS+", Signature="+signature);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("signature_unavailable");
        }
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    static String request(ConnectorHttp http,QuoteKey key,List<String> symbols,SourceDispatch gate) {
        String body=body(symbols);
        return gate.exchange(()->http.sendLimited("POST",ENDPOINT,sign(key,body,Instant.now().getEpochSecond()),
                body,gate.bytes(),gate.millis())).body();
    }
}
