package com.linkmind.connector.execution;

import com.linkmind.connector.protocol.ConnectorHttp.Response;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.function.Function;

/** Read only change sequence numbers. Mailbox activity alone never becomes a matching message or a notification. */
record GmailHistory(String cursor, String detail) {
    static final String ROOT="https://gmail.googleapis.com/gmail/v1/users/me/";
    private static final GmailHistory UNAVAILABLE=new GmailHistory(null,"无法核对邮箱变更，仅比较查询快照");

    static boolean supported(String endpoint,String auth,String tool,String field) {
        return "https://gmailmcp.googleapis.com/mcp/v1".equals(endpoint) && "OAUTH".equals(auth)
                && "search_threads".equals(tool) && "pageToken".equals(field);
    }

    static GmailHistory read(ObjectMapper json,String start, Function<String,Response> fetch) {
        if (start==null) return baseline(json,fetch,"已记录邮箱变更起点");
        String path=ROOT+"history?fields=historyId%2CnextPageToken%2Chistory%28id%29&startHistoryId="+encode(start);
        String next="";
        boolean changed=false;
        var seen=new HashSet<String>();
        for (int i=0;i<8;i++) {
            var response=fetch.apply(path+(next.isEmpty()?"":"&pageToken="+encode(next)));
            if (response.status()==404) return baseline(json,fetch,"邮箱变更位置已过期，期间可能有遗漏，已按原查询重建");
            if (response.status()!=200) return UNAVAILABLE;
            var page=json.readTree(response.body());
            changed |= !page.path("history").isEmpty();
            next=page.path("nextPageToken").asString("");
            if (next.isEmpty()) {
                String head=page.path("historyId").asString("");
                if (head.isBlank()) return UNAVAILABLE;
                return new GmailHistory(head,changed?"邮箱有活动，已按原条件核对":"邮箱变更记录无新增");
            }
            if (next.isBlank() || next.length()>4096 || !seen.add(next)) break;
        }
        return baseline(json,fetch,"邮箱变更记录未读完，期间可能有遗漏，已按原查询重建");
    }

    private static GmailHistory baseline(ObjectMapper json,Function<String,Response> fetch,String detail) {
        var response=fetch.apply(ROOT+"profile?fields=historyId");
        if (response.status()!=200) return UNAVAILABLE;
        String head=json.readTree(response.body()).path("historyId").asString("");
        return head.isBlank() ? UNAVAILABLE : new GmailHistory(head,detail);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value,StandardCharsets.UTF_8);
    }
}
