package com.linkmind.channel.archive;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HistoryWindowTest {
    private final ObjectMapper json=new ObjectMapper();

    private ChannelArchive.Query query(String cursor) {
        return new ChannelArchive.Query(ChannelArchive.Kind.MESSAGES,null,null,cursor,null,0,null,
                Instant.EPOCH,Instant.EPOCH.plusSeconds(60),true);
    }

    private ObjectNode page(String cursor,String... ids) {
        var data=json.createObjectNode().put("nextCursor",cursor).put("scanned",ids.length)
                .put("partial",false).put("asOfEventCursor","1");
        var items=data.putArray("items");
        for (var id:ids) items.addObject().put("threadId",id.substring(0,1)).put("id",id.substring(1));
        return data;
    }

    @Test
    void botSearchUsesLocalPositionsEvenWhenMessageIdsAreUnordered() {
        var c=new com.linkmind.channel.ChannelMapper.Connection("owner","bot","me",true,1,123,"","","clawbot","Bot",null);
        var files=List.of(com.linkmind.channel.ChannelEndpoint.Attachment.of("pdf","合同.pdf"));
        var query=new ChannelArchive.Query(ChannelArchive.Kind.MESSAGES,"room","合同",null,null,0,"sender",
                Instant.EPOCH,Instant.EPOCH.plusSeconds(60),true);
        var result=BotHistory.read(json,c,query,id->{throw new AssertionError("No detail lookup");},cursor->{
            int before=cursor==null ? 101 : Integer.parseInt(cursor);
            return java.util.stream.IntStream.rangeClosed(1,Math.min(51,before-1)).map(i->before-i)
                    .mapToObj(i->new BotHistory(Integer.toString(i),"native-"+(100-i),"sender","User","[文件]",
                            Instant.EPOCH.plusSeconds(i).atOffset(java.time.ZoneOffset.UTC),false,null,
                            i==50 || i==60 ? files : List.of())).toList();
        });
        assertEquals(100,result.path("scanned").asInt());
        assertEquals(1,result.path("returned").asInt());
        assertEquals("native-50",result.at("/items/0/id").asString());
        assertEquals("合同.pdf",result.at("/items/0/attachments/0/name").asString());
        assertFalse(result.path("more").asBoolean());
        assertTrue(result.path("partial").asBoolean());
    }

    @Test
    void emptyPagesAreNotTheEndAndIdsAreScopedToEachResource() {
        var result=HistoryWindow.read(json,query(null),(cursor,limit)->switch (cursor) {
            case null -> page("one");
            case "one" -> page("two","a1","a2");
            case "two" -> page("three","a2","b1").put("beforeWindow",true);
            default -> throw new AssertionError("Past the certified boundary");
        });
        assertEquals(3,result.path("returned").asInt());
        assertEquals(4,result.path("scanned").asInt());
        assertEquals("b",result.at("/items/2/threadId").asString());
        assertFalse(result.path("more").asBoolean());
    }

    @Test
    void changedSnapshotOrGapSurvivesLaterGoodPages() {
        for (var degraded:List.of(page("b").put("partial",true),page("b").put("asOfEventCursor","2"))) {
            var result=HistoryWindow.read(json,query(null),(cursor,limit)->switch (cursor) {
                case null -> page("a");
                case "a" -> degraded;
                default -> page(null);
            });
            assertTrue(result.path("partial").asBoolean());
            assertFalse(result.path("more").asBoolean());
        }
    }

    @Test
    void stopsAtPageBoundaryAndResumesEvenForSparseMatches() {
        var cursors=new ArrayList<String>();
        var result=HistoryWindow.read(json,query("start"),(cursor,limit)->{
            cursors.add(cursor);
            return page("next"+cursors.size());
        });
        assertEquals(List.of("start","next1","next2","next3"),cursors);
        assertTrue(result.path("more").asBoolean());
        assertEquals("next4",result.path("nextCursor").asString());
    }

    @Test
    void cyclicCursorFailsInsteadOfClaimingCompletion() {
        assertThrows(IllegalArgumentException.class,()->HistoryWindow.read(json,query("first"),
                (cursor,limit)->page(cursor.equals("first") ? "second" : "first")));
    }

    @Test
    void compactModelInputKeepsNativeProofOnOriginal() {
        var result=HistoryWindow.read(json,query(null),(cursor,limit)->page(null,"a1"));
        ((ObjectNode)result.at("/items/0")).put("serverId","123").put("fingerprint","hash").put("body","time changed");
        var copy=result.deepCopy();
        ArchiveTools.compactWindow(copy);
        assertFalse(copy.at("/items/0").has("serverId"));
        assertFalse(copy.at("/items/0").has("fingerprint"));
        assertEquals("hash",result.at("/items/0/fingerprint").asString());
        assertEquals("time changed",copy.at("/items/0/body").asString());
    }
}
