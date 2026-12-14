package com.linkmind.connector.execution;

import com.linkmind.connector.protocol.ConnectorTransport.Tool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static com.linkmind.connector.execution.WatchSnapshot.*;
import static com.linkmind.connector.protocol.ConnectorTransport.parseArguments;
import static org.junit.jupiter.api.Assertions.*;

class WatchSnapshotTest {
    private final JsonNode query = parseArguments("{\"q\":\"topic\"}");
    private final JsonNode first = parseArguments("{\"rows\":[{\"id\":1}],\"nextPageToken\":\"opaque\"}");

    @Test
    void onlyUnambiguousReadOnlySchemasOfferPagination() {
        var schema = parseArguments("{\"type\":\"object\",\"properties\":{\"pageToken\":{\"type\":\"string\"}}}");
        var tool = new Tool("list","",schema,true);
        assertEquals("pageToken",pageField(tool,query));
        assertNull(pageField(tool,parseArguments("{\"pageToken\":\"start\"}")));
        assertNull(pageField(new Tool("list","",schema,false),query));
        assertNull(pageField(new Tool("list","",schema,true,true),query));
        var ambiguous = parseArguments("{\"type\":\"object\",\"properties\":{\"pageToken\":{\"type\":\"string\"},\"cursor\":{\"type\":\"string\"}}}");
        assertNull(pageField(new Tool("list","",ambiguous,true),query));
    }

    @Test
    void defaultGrantNeverFollowsTheCursor() {
        var snapshot = collect(query,null,args->{assertEquals(query,args);return first;});
        assertEquals(1,snapshot.pages());
        assertTrue(snapshot.more());
        assertFalse(snapshot.data().has("nextPageToken"));
        assertTrue(first.has("nextPageToken"));
    }

    @Test
    void structuredResultsUseTheVerifiedCursorOnly() {
        var result = collect(query,"cursor",args->parseArguments(args.has("cursor")
                ? "{\"structuredContent\":{\"rows\":[{\"id\":3}]}}"
                : "{\"structuredContent\":{\"rows\":[{\"id\":2}],\"nextCursor\":\"abc\"}}"));
        assertEquals(2,result.pages());
        assertFalse(result.data().toString().contains("abc"));
        assertThrows(Incomplete.class,()->collect(query,"cursor",args->
                parseArguments("{\"nextCursor\":\"A\",\"nextPageToken\":\"B\"}")));
    }

    @Test
    void onlyTheApprovedCursorChangesBetweenRequests() {
        var calls = new ArrayList<JsonNode>();
        var snapshot = collect(query,"pageToken",args->{
            calls.add(args);
            return calls.size()==1 ? first : parseArguments("{\"rows\":[{\"id\":2}]}");
        });
        assertEquals(2,calls.size());
        assertFalse(query.has("pageToken"));
        assertEquals(parseArguments("{\"q\":\"topic\",\"pageToken\":\"opaque\"}"),calls.getLast());
        assertEquals(2,snapshot.pages());
        assertFalse(snapshot.more());
        assertFalse(snapshot.data().toString().contains("opaque"));
        assertEquals(2,snapshot.data().at("/1/rows/0/id").asInt());
    }

    @Test
    void partialSnapshotsNeverBecomeTheNextBaseline() {
        assertThrows(Incomplete.class,()->collect(query,"pageToken",args->first));
        assertThrows(Incomplete.class,()->collect(query,"pageToken",args->parseArguments("{\"nextCursor\":\"other\"}")));
        assertThrows(Incomplete.class,()->collect(query,"pageToken",args->parseArguments("{\"value\":\""+"x".repeat(32000)+"\"}")));
        var calls = new AtomicInteger();
        assertThrows(Incomplete.class,()->collect(query,"pageToken",args->
                parseArguments("{\"structuredContent\":{\"nextPageToken\":\""+calls.incrementAndGet()+"\"}}")));
        assertEquals(8,calls.get());
        assertThrows(IllegalStateException.class,()->collect(query,"pageToken",args->{
            if (args.has("pageToken")) throw new IllegalStateException("permission lost");
            return first;
        }));
    }

    @Test
    void reorderingIdentifiedRecordsIsNotANewChange() {
        var before = parseArguments("[{\"id\":1,\"value\":42},{\"id\":2}]");
        assertEquals(digest(before),digest(parseArguments("[{\"id\":2},{\"value\":42,\"id\":1}]")));
        assertNotEquals(digest(before),digest(parseArguments("[{\"id\":2},{\"value\":43,\"id\":1}]")));
        assertNotEquals(digest(parseArguments("[1,2]")),digest(parseArguments("[2,1]")));
    }
}
