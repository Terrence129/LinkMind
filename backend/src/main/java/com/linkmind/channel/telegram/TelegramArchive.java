package com.linkmind.channel.telegram;

import com.linkmind.channel.ChannelEndpoint.*;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.ChannelArchive;
import com.linkmind.channel.archive.HistoryWindow;
import com.linkmind.media.MediaReader;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.function.Function;

@Component
record TelegramArchive(TelegramStore store,ObjectMapper json,TelegramApi api,MediaReader reader) implements Reader,ChannelArchive {
    public String application() { return "telegram"; }

    public Function<String,String> contactIds(Connection c) {
        return thread->thread.matches("[1-9][0-9]*") ? thread : null;
    }

    public Directory previews(Connection c,Set<String> threads) {
        var previews=new HashMap<String,Preview>();
        var incoming=new HashMap<String,Set<String>>();
        for (var r:store.latest(c.id())) if (threads.contains(r.thread()))
            previews.put(r.thread(),new Preview(r.text(),r.sent().toString(),"",List.of()));
        for (var r:store.incoming(c.id())) if (threads.contains(r.thread()))
            incoming.computeIfAbsent(r.thread(),ignored->new HashSet<>()).add(Long.toString(r.id()));
        return new Directory(new Face("@"+c.ownUsername(),c.enabled()?c.accountId():null),previews,new Incoming(incoming,true));
    }

    public Picture avatar(Connection c,String subject) {
        if (!c.enabled() || !subject.matches("[1-9][0-9]{0,17}")) return null;
        var photos=api.call(c,"getUserProfilePhotos",Map.of("user_id",Long.parseLong(subject),"limit",1)).path("photos");
        var sizes=photos.path(0);
        if (sizes.isEmpty()) return null;
        String file=sizes.path(0).path("file_id").asString("");
        return file.isBlank()?null:new Picture("image/jpeg",api.download(c,file,1024*1024));
    }

    public Picture portrait(Connection c,Query q) {
        String subject=q.thread()==null?c.accountId():q.author()==null?q.thread():q.author();
        if (q.author()!=null && !store.seen(c.id(),q.thread(),subject)) throw new IllegalArgumentException();
        return avatar(c,subject);
    }

    public List<String> inspect(Connection c,Query q,ObjectNode result,boolean vision) {
        var row=store.message(c.id(),q.thread(),Long.parseLong(q.message()));
        if (row==null || row.file()==null || !row.media().equals(result.path("kind").asString(""))) throw new IllegalArgumentException();
        var material=read(c,row,q.offset(),vision);
        result.set("contentEvidence",material.evidence());
        return material.images();
    }

    private MediaReader.Result read(Connection c,TelegramStore.Row row,int offset,boolean vision) {
        var data=api.download(c,row.file(),20*1024*1024);
        var material=reader.read(c.ownerId(),row.media(),data,offset,vision,true);
        if (!row.equals(store.message(c.id(),row.thread(),row.id()))) throw new IllegalArgumentException();
        return material;
    }

    public Optional<MediaReader.Result> quotedMedia(Connection c,Query current,JsonNode background,boolean vision) {
        var row=store.message(c.id(),current.thread(),Long.parseLong(current.message()));
        var quote=quote(row);
        if (quote==null || !quote.text().equals(background.path("quote").asString(""))) return Optional.empty();
        for (var line:background.path("recent")) {
            if (!line.path("quoted").asBoolean(false) || !current.thread().equals(line.path("threadId").asString(""))
                    || !quote.serverId().equals(line.path("id").asString(""))) continue;
            var source=store.message(c.id(),current.thread(),Long.parseLong(quote.serverId()));
            if (source!=null && source.file()!=null) return Optional.of(read(c,source,0,vision));
        }
        return Optional.empty();
    }

    private Quote quote(TelegramStore.Row row) {
        if (row==null || row.context()==null) return null;
        var reply=json.readTree(row.context()).path("reply");
        return reply.isObject() ? json.treeToValue(reply,Quote.class) : null;
    }
    public Picture sticker(Connection c,ChannelMapper.Thread thread,String id) { return null; }

    private Message display(TelegramStore.Row r) {
        if (r==null) return null;
        String id=Long.toString(r.id());
        return new Message(id,id,r.name(),r.outgoing()?null:r.sender(),r.outgoing()?"outgoing":"incoming",r.sent().toString(),r.text(),
                quote(r),false,Set.of("copy"),null);
    }

    private List<TelegramStore.Row> page(Connection c,String thread,String cursor) {
        return store.page(c.id(),thread,cursor==null ? Long.MAX_VALUE : Long.parseLong(cursor));
    }

    private String next(List<TelegramStore.Row> rows) {
        return rows.size()>50 ? Long.toString(rows.get(49).id()) : null;
    }

    public Page messages(Connection c,ChannelMapper.Thread thread,String cursor,String anchor) {
        var rows=page(c,thread.threadId(),cursor);
        var original=anchor==null ? null : display(store.message(c.id(),thread.threadId(),Long.parseLong(anchor)));
        return new Page(rows.stream().limit(50).map(this::display).toList(),next(rows),true,original,"cache");
    }

    public JsonNode fetch(Connection c,Query q) {
        if (q.kind()==Kind.MEDIA) {
            var row=store.message(c.id(),q.thread(),Long.parseLong(q.message()));
            if (row==null || row.file()==null || row.media()==null || (q.receivedSender()!=null &&
                    (row.outgoing() || !q.receivedSender().equals(row.sender()) || !MediaReader.IMAGES.contains(row.media()))))
                throw new IllegalArgumentException();
            return json.createObjectNode().put("threadId",q.thread()).put("id",q.message()).put("kind",row.media());
        }
        if (q.kind()==Kind.MESSAGE) {
            var row=store.message(c.id(),q.thread(),Long.parseLong(q.message()));
            if (row==null || !matches(row,q)) throw new IllegalArgumentException();
            return render(row,q.offset(),4000).put("partial",true);
        }
        if (q.kind()!=Kind.MESSAGES) throw new IllegalArgumentException();
        return HistoryWindow.read(json,q,(cursor,limit)->{
            var rows=page(c,q.thread(),cursor);
            var result=json.createObjectNode().put("partial",true).put("scanned",Math.min(rows.size(),50))
                    .put("coverage","Telegram Bot local messages only").put("nextCursor",next(rows))
                    .put("asOfEventCursor",c.cursor());
            var items=result.putArray("items");
            rows.stream().limit(50).filter(r->matches(r,q)).forEach(r->items.add(render(r,0,400)));
            return result;
        });
    }

    private boolean matches(TelegramStore.Row r,Query q) {
        var time=r.sent().toInstant();
        return (q.author()==null || q.author().equals(r.sender())) && (q.search()==null || r.text().contains(q.search()))
                && (q.from()==null || !time.isBefore(q.from())) && (q.until()==null || time.isBefore(q.until()));
    }

    private ObjectNode render(TelegramStore.Row row,int start,int size) {
        String text=row.text();
        if (start<0 || start>=text.length() || Character.isLowSurrogate(text.charAt(start))) throw new IllegalArgumentException();
        int end=Math.min(text.length(),start+size);
        if (end<text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        var item=json.createObjectNode().put("threadId",row.thread()).put("id",Long.toString(row.id()))
                .put("senderId",row.sender()).put("senderName",row.name()).put("createdAt",row.sent().toInstant().toString())
                .put("direction",row.outgoing()?"outgoing":"incoming").put("body",text.substring(start,end));
        item.put("serverId",Long.toString(row.id()));
        var quote=quote(row);
        if (quote!=null && !quote.serverId().isBlank()) item.put("quotedServerId",quote.serverId());
        if (row.file()!=null) item.put("media",true);
        if (end<text.length()) item.put("truncated",true).put("nextOffset",end);
        return item;
    }
}
