package com.linkmind.channel.clawbot;

import com.linkmind.channel.ChannelEndpoint.*;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.ChannelArchive;
import com.linkmind.channel.archive.BotHistory;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.media.MediaReader;
import com.linkmind.media.MediaFormat;
import com.linkmind.channel.clawbot.ClawBotMedia.Bundle;
import com.linkmind.channel.clawbot.ClawBotMedia.Part;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

@Component
record ClawBotArchive(ClawBotStore store,ChannelMapper channels,ClawBotMedia media,MediaReader reader,
                      ConnectorVault vault,ObjectMapper json) implements Reader,ChannelArchive {
    public boolean multipleAttachments() { return true; }
    public String application() { return "clawbot"; }
    public Picture avatar(Connection c,String subject) { return null; }
    public Picture sticker(Connection c,ChannelMapper.Thread thread,String message) { return null; }

    public Directory previews(Connection c,Set<String> threads) {
        var a=store.account(c.id());
        var row=store.latest(c.id());
        var ids=store.incoming(c.id());
        if (!threads.contains(a.peer())) throw new IllegalArgumentException();
        return new Directory(new Face("微信 ClawBot",null),row==null?Map.of():
                Map.of(a.peer(),new Preview(row.text(),row.sent().toString(),"",List.of())),
                new Incoming(Map.of(a.peer(),Set.copyOf(ids.stream().limit(1000).toList())),ids.size()>1000));
    }

    String seal(Connection c,String message,String caption,List<Part> parts) {
        if (parts.isEmpty()) return null;
        // Keep the original authenticated context so existing image references remain readable.
        return vault.seal(ClawBotApi.key(c)+":"+message+":image",json.writeValueAsString(new Bundle(caption,parts)));
    }

    private Bundle bundle(Connection c,ClawBotStore.Row row) {
        var data=json.readTree(vault.open(ClawBotApi.key(c)+":"+row.id()+":image",row.media()));
        if (data.has("parts")) return json.treeToValue(data,Bundle.class);
        // Before V188 the encrypted value was a single image_item.
        return new Bundle("[图片]".equals(row.text())?"":row.text(),List.of(new Part("image","",data,"")));
    }

    private Message display(Connection c,ClawBotStore.Row row) {
        if (row==null) return null;
        Bundle bundle=row.media()==null ? null : bundle(c,row);
        String text=bundle==null ? row.text() : bundle.caption();
        return new Message(row.id(),row.id(),row.outgoing()?"微信 ClawBot":"我的微信",null,
                row.outgoing()?"outgoing":"incoming",row.sent().toString(),text,null,false,
                text.isBlank()?Set.of():Set.of("copy"),Long.toString(row.seq()),null,
                bundle==null ? List.of() : bundle.parts().stream().map(Part::display).toList());
    }

    public Page messages(Connection c,ChannelMapper.Thread thread,String cursor,String anchor) {
        if (!thread.threadId().equals(store.account(c.id()).peer())) throw new IllegalArgumentException();
        var rows=store.page(c.id(),cursor==null?Long.MAX_VALUE:Long.parseLong(cursor));
        return new Page(rows.stream().limit(50).map(row->display(c,row)).toList(),rows.size()>50?Long.toString(rows.get(49).seq()):null,
                false,anchor==null?null:display(c,store.message(c.id(),anchor)),"cache");
    }

    public Content attachment(Connection c,ChannelMapper.Thread thread,String message,String revision,int index,boolean preview) {
        var row=store.message(c.id(),message);
        if (row==null || row.media()==null || !revision.equals(Long.toString(row.seq()))
                || !thread.threadId().equals(store.account(c.id()).peer())) throw new IllegalArgumentException();
        var part=bundle(c,row).parts().get(index);
        byte[] bytes=media.bytes(part.data());
        if (preview) bytes=reader.worker().playable(bytes);
        if (!row.equals(store.message(c.id(),message)) || !thread.threadId().equals(store.account(c.id()).peer()))
            throw new IllegalArgumentException();
        return new Content(part.display(),bytes);
    }

    // iLink has no general WeChat history. Revalidate the one paired local thread even for explicit reads.
    private boolean current(Connection c,Query q) {
        if (q.thread()==null || channels.ownerLink(c.ownerId(),c.id())
                .filter(l->l.identifies(q.thread()) && q.thread().equals(l.threadId())).isEmpty()) return false;
        if (channels.permissions(c.ownerId(),c.id()).filter(g->g.version()==c.version()
                && (q.kind()!=Kind.MEDIA || g.mediaRead())).isEmpty()) return false;
        if (q.receivedSender()!=null) return q.kind()==Kind.MEDIA && q.receivedSender().equals(q.thread());
        return channels.thread(c.ownerId(),c.id(),q.thread()).filter(ChannelMapper.Thread::available)
                .flatMap(t->channels.access(c.ownerId(),t.conversationId())).filter(ChannelMapper.Access::history).isPresent();
    }

    public JsonNode fetch(Connection c,Query q) {
        if (!current(c,q)) throw new IllegalArgumentException();
        if (q.kind()==Kind.MEDIA)
            return json.createObjectNode().put("threadId",q.thread()).put("id",q.message()).put("kind","media");
        return BotHistory.read(json,c,q,id->history(c,q,store.message(c.id(),id)),
                cursor->store.page(c.id(),cursor==null?Long.MAX_VALUE:Long.parseLong(cursor)).stream()
                        .map(row->history(c,q,row)).toList());
    }

    private BotHistory history(Connection c,Query q,ClawBotStore.Row row) {
        if (row==null) return null;
        var files=row.media()==null ? List.<Attachment>of() : bundle(c,row).parts().stream().map(Part::display).toList();
        return new BotHistory(Long.toString(row.seq()),row.id(),row.outgoing()?c.accountId():q.thread(),
                row.outgoing()?"微信 ClawBot":"我的微信",row.text(),row.sent(),row.outgoing(),null,files);
    }

    public List<String> inspect(Connection c,Query q,ObjectNode result,boolean vision) {
        var row=store.message(c.id(),q.message());
        if (row==null || (q.receivedSender()!=null && row.outgoing()) || row.media()==null || !current(c,q)) throw new IllegalArgumentException();
        var parts=bundle(c,row).parts();
        java.util.function.BooleanSupplier valid=()->current(c,q) && row.equals(store.message(c.id(),q.message()));
        var images=new ArrayList<String>();
        var evidence=result.putObject("contentEvidence").putArray("parts");
        int remaining=ClawBotMedia.MAX;
        if (q.attachment()!=null && q.attachment()>=parts.size()) throw new IllegalArgumentException();
        boolean listing=q.receivedSender()==null && q.attachment()==null && parts.size()>1;
        if (listing) result.put("selectAttachment",true);
        for (int i=0;i<parts.size();i++) {
            if (q.attachment()!=null && i!=q.attachment()) continue;
            var part=parts.get(i);
            var file=part.display();
            var item=evidence.addObject().put("index",i).put("type",file.type()).put("name",file.name());
            if (listing) continue;
            if (!valid.getAsBoolean() || (q.imageOnly() && !"image".equals(part.kind()))) throw new IllegalArgumentException();
            if (!part.transcript().isBlank()) {
                item.put("transcriptSource","WEIXIN");
                if (q.receivedSender()==null) item.put("transcript",part.transcript());
                continue;
            }
            try {
                if (remaining<=0 || images.size()>=6) throw new IllegalArgumentException();
                byte[] bytes=media.bytes(part.data());
                remaining-=bytes.length;
                if (remaining<0) throw new IllegalArgumentException();
                String kind=MediaFormat.kind(bytes,part.name(),file.type()+"/");
                if (q.imageOnly() && !MediaReader.IMAGES.contains(kind)) throw new IllegalArgumentException();
                var read=reader.read(c.ownerId(),kind,bytes,q.offset(),vision,true,valid);
                if (images.size()+read.images().size()>6) throw new IllegalArgumentException();
                images.addAll(read.images());
                item.set("content",read.evidence());
            } catch (RuntimeException unavailable) {
                item.put("unavailable",true);
            }
        }
        if (!valid.getAsBoolean()) throw new IllegalArgumentException();
        return images;
    }
}
