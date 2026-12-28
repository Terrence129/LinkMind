package com.linkmind.channel.telegram;

import com.linkmind.channel.ChannelEndpoint.*;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.ChannelArchive;
import com.linkmind.channel.archive.BotHistory;
import com.linkmind.media.MediaReader;
import com.linkmind.media.MediaFormat;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.function.Function;

@Component
record TelegramArchive(TelegramStore store,ObjectMapper json,TelegramApi api,MediaReader reader,ChannelMapper channels) implements Reader,ChannelArchive {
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
        String kind=MediaFormat.kind(data,"attachment."+row.media(),attachment(row).type()+"/");
        if (MediaReader.IMAGES.contains(row.media()) && !MediaReader.IMAGES.contains(kind)) throw new IllegalArgumentException();
        var material=reader.read(c.ownerId(),kind,data,offset,vision,true,()->
                channels.permissions(c.ownerId(),c.id()).filter(p->p.mediaRead() && p.version()==c.version()).isPresent()
                        && row.equals(store.message(c.id(),row.thread(),row.id())));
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

    private Attachment attachment(TelegramStore.Row row) {
        String name=row.context()==null ? null : json.readTree(row.context()).path("filename").asString(null);
        return Attachment.of(row.media(),name);
    }

    private String revision(TelegramStore.Row row) {
        return com.linkmind.Sha256.hex(row.thread()+"\n"+row.id()+"\n"+row.file());
    }

    public Content attachment(Connection c,ChannelMapper.Thread thread,String message,String revision,int index,boolean preview) {
        var row=store.message(c.id(),thread.threadId(),Long.parseLong(message));
        if (index!=0 || row==null || row.file()==null || !revision(row).equals(revision)) throw new IllegalArgumentException();
        var bytes=api.download(c,row.file(),20*1024*1024);
        if (preview) bytes=reader.worker().playable(bytes);
        if (!row.equals(store.message(c.id(),thread.threadId(),row.id()))) throw new IllegalArgumentException();
        return new Content(attachment(row),bytes);
    }

    private Message display(TelegramStore.Row r) {
        if (r==null) return null;
        String id=Long.toString(r.id());
        boolean attached=r.file()!=null && r.media()!=null;
        String text=attached && r.context()!=null ? json.readTree(r.context()).path("caption").asString(r.text()) : r.text();
        return new Message(id,id,r.name(),r.outgoing()?null:r.sender(),r.outgoing()?"outgoing":"incoming",r.sent().toString(),text,
                quote(r),false,text.isBlank()?Set.of():Set.of("copy"),attached?revision(r):null,null,
                attached?List.of(attachment(r)):List.of());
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
                    (row.outgoing() || !q.receivedSender().equals(row.sender()) || q.imageOnly() && !MediaReader.IMAGES.contains(row.media()))))
                throw new IllegalArgumentException();
            return json.createObjectNode().put("threadId",q.thread()).put("id",q.message()).put("kind",row.media());
        }
        return BotHistory.read(json,c,q,id->history(store.message(c.id(),q.thread(),Long.parseLong(id))),
                cursor->page(c,q.thread(),cursor).stream().map(this::history).toList());
    }

    private BotHistory history(TelegramStore.Row row) {
        if (row==null) return null;
        var parent=quote(row);
        String id=Long.toString(row.id());
        return new BotHistory(id,id,row.sender(),row.name(),row.text(),row.sent(),row.outgoing(),
                parent==null?null:parent.serverId(),row.file()==null?List.of():List.of(attachment(row)));
    }
}
