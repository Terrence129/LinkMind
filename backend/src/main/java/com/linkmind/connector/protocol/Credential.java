package com.linkmind.connector.protocol;

import java.util.HashMap;
import java.util.Map;

/** Backend-only. The reviewed endpoint is checked again before constructing the HTTP request. */
public record Credential(String endpoint,String value,boolean apiKey,boolean codeZero) {
    public static Credential bearer(String token) {
        return new Credential(null,token,false,false);
    }

    @Override public String toString() { return "[credential]"; }

    static Map<String,String> headers(String endpoint,Credential auth) {
        var headers=new HashMap<String,String>();
        headers.put("Accept","application/json");
        if (auth!=null) {
            if (auth.apiKey) {
                if (!endpoint.equals(auth.endpoint)) throw new ConnectorTransport.Changed();
                headers.put("X-api-key",auth.value);
            } else headers.put("Authorization","Bearer "+auth.value);
        }
        return headers;
    }
}
