package com.linkmind.connector.execution;

import com.linkmind.connector.protocol.ConnectorHttp.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GmailHistoryTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test void explicitGmailSearchOnly() {
        String url="https://gmailmcp.googleapis.com/mcp/v1";
        assertTrue(GmailHistory.supported(url,"OAUTH","search_threads","pageToken"));
        assertFalse(GmailHistory.supported(url+"/extra","OAUTH","search_threads","pageToken"));
        assertFalse(GmailHistory.supported(url,"TOKEN","search_threads","pageToken"));
        assertFalse(GmailHistory.supported(url,"OAUTH","list_labels","pageToken"));
        assertFalse(GmailHistory.supported(url,"OAUTH","search_threads",null));
    }

    @Test void opaqueTokensAndOnlyAdvanceAfterTheFinalPage() {
        var calls=new ArrayList<String>();
        var result=GmailHistory.read(json,"100",url->{
            calls.add(url);
            assertTrue(url.startsWith(GmailHistory.ROOT+"history?fields=historyId%2CnextPageToken%2Chistory%28id%29&startHistoryId=100"));
            return new Response(200,Map.of(),calls.size()==1 ?
                    """
                    {"history":[{"id":"101"}],"historyId":"105","nextPageToken":"x&z"}
                    """ : "{\"historyId\":\"106\"}");
        });
        assertEquals("106",result.cursor());
        assertTrue(calls.getLast().endsWith("&pageToken=x%26z"));
        assertTrue(result.detail().contains("有活动"));
    }

    @Test void expiredOrRepeatedTokensSignalAGapAndNoPermissionKeepsOldCursor() {
        for (int code:new int[]{404,200}) {
            var result=GmailHistory.read(json,"200",url->url.endsWith("profile?fields=historyId")
                    ? new Response(200,Map.of(),"{\"historyId\":\"210\"}")
                    : new Response(code,Map.of(),"{\"nextPageToken\":\"loop\"}"));
            assertEquals("210",result.cursor());
            assertTrue(result.detail().contains("遗漏"));
        }
        assertNull(GmailHistory.read(json,"200",url->new Response(403,Map.of(),"")).cursor());
    }
}
