package com.linkmind.channel.archive;

import com.linkmind.channel.ChannelEndpoint.Attachment;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.ChannelArchive.Query;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Function;

/** Local Bot pages are partial. Search metadata without fetching any attachment. */
public record BotHistory(String position,String id,String sender,String name,String text,OffsetDateTime sent,boolean outgoing,
                         String quoted,List<Attachment> media) {
    public static JsonNode read(ObjectMapper json,Connection c,Query q,Function<String,BotHistory> lookup,
                                Function<String,List<BotHistory>> page) {
        if (q.kind()==ChannelArchive.Kind.MESSAGE) {
            var row=lookup.apply(q.message());
            if (row==null || !row.matches(q)) throw new IllegalArgumentException();
            return row.render(json,q.thread(),q.offset(),4000).put("partial",true);
        }
        if (q.kind()!=ChannelArchive.Kind.MESSAGES) throw new IllegalArgumentException();
        return HistoryWindow.read(json,q,(cursor,limit)->{
            var rows=page.apply(cursor);
            String next=rows.size()>limit?rows.get(limit-1).position():null;
            var result=json.createObjectNode().put("partial",true).put("scanned",Math.min(rows.size(),limit))
                    .put("coverage",c.label()+" local messages only").put("nextCursor",next).put("asOfEventCursor",c.cursor());
            var items=result.putArray("items");
            rows.stream().limit(limit).filter(r->r.matches(q)).forEach(r->items.add(r.render(json,q.thread(),0,400)));
            return result;
        });
    }

    private boolean matches(Query q) {
        var time=sent.toInstant();
        return (q.author()==null || q.author().equals(sender))
                && (q.search()==null || text.contains(q.search()) || media.stream().anyMatch(a->a.name().contains(q.search())))
                && (q.from()==null || !time.isBefore(q.from())) && (q.until()==null || time.isBefore(q.until()));
    }

    private ObjectNode render(ObjectMapper json,String thread,int start,int size) {
        if (start<0 || start>=Math.max(1,text.length()) || !text.isEmpty() && Character.isLowSurrogate(text.charAt(start))) throw new IllegalArgumentException();
        int end=Math.min(text.length(),start+size);
        if (end<text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        var item=json.createObjectNode().put("threadId",thread).put("id",id).put("serverId",id)
                .put("senderId",sender).put("senderName",name).put("createdAt",sent.toInstant().toString())
                .put("direction",outgoing?"outgoing":"incoming").put("body",text.substring(start,end));
        if (quoted!=null && !quoted.isBlank()) item.put("quotedServerId",quoted);
        if (!media.isEmpty()) item.put("media",true).set("attachments",json.valueToTree(media));
        if (end<text.length()) item.put("truncated",true).put("nextOffset",end);
        return item;
    }
}
