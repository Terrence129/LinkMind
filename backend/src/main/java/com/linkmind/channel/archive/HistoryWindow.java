package com.linkmind.channel.archive;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.List;

/** Bounded batching over normalized adapter pages. The adapter alone can certify a time boundary. */
public final class HistoryWindow {
    private HistoryWindow() {}
    @FunctionalInterface
    public interface Page { ObjectNode fetch(String cursor, int limit); }

    // Native message pages are newest first. Filter locally, including pages containing no matches.
    // Bound both transport work and prompt size; never truncate a page and discard its continuation.
    public static ObjectNode read(ObjectMapper json, ChannelArchive.Query q, Page source) {
        return read(json,q,4,source);
    }

    public static ObjectNode read(ObjectMapper json, ChannelArchive.Query q, int pageLimit, Page source) {
        var result=json.createObjectNode();
        var items=result.putArray("items");
        var seen=new java.util.HashSet<List<String>>();
        var cursors=new java.util.HashSet<String>();
        String cursor=q.cursor();
        boolean partial=false;
        int pages=0, scanned=0, size=0;
        JsonNode snapshot=null;
        do {
            if (!cursors.add(cursor)) throw new IllegalArgumentException();
            var data=source.fetch(cursor,50);
            pages++;
            scanned+=data.path("scanned").asInt();
            partial|=data.path("partial").asBoolean();
            if (pages==1) snapshot=data.get("asOfEventCursor");
            else if (!java.util.Objects.equals(snapshot,data.get("asOfEventCursor"))) partial=true;
            if (data.has("coverage")) result.set("coverage",data.get("coverage"));
            if (data.has("databases")) result.set("databases",data.get("databases"));
            for (var row:data.path("items")) {
                if (!seen.add(List.of(row.path("threadId").asString(),row.path("id").asString()))) continue;
                items.add(row);
                size+=row.toString().length();
            }
            cursor=data.path("beforeWindow").asBoolean(false) ? null : data.path("nextCursor").asString(null);
            if (cursor!=null && cursors.contains(cursor)) throw new IllegalArgumentException();
        } while (cursor!=null && pages<pageLimit && size<20000);
        if (snapshot!=null) result.set("asOfEventCursor",snapshot);
        result.put("from",q.from()==null ? null : q.from().toString())
              .put("until",q.until()==null ? null : q.until().toString())
              .put("pages",pages).put("scanned",scanned).put("returned",items.size())
              .put("partial",partial).put("nextCursor",cursor).put("more",cursor!=null);
        return result;
    }
}
