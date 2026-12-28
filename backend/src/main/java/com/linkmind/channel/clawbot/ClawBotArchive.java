package com.linkmind.channel.clawbot;

import com.linkmind.channel.ChannelEndpoint.*;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.ChannelArchive;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.media.MediaReader;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

@Component
record ClawBotArchive(ClawBotStore store,ChannelMapper channels,ClawBotMedia media,MediaReader reader,
                      ConnectorVault vault,ObjectMapper json) implements Reader,ChannelArchive {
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

    private Message display(ClawBotStore.Row row) {
        if (row==null) return null;
        return new Message(row.id(),row.id(),row.outgoing()?"微信 ClawBot":"我的微信",null,
                row.outgoing()?"outgoing":"incoming",row.sent().toString(),row.text(),null,false,Set.of("copy"),null);
    }

    public Page messages(Connection c,ChannelMapper.Thread thread,String cursor,String anchor) {
        if (!thread.threadId().equals(store.account(c.id()).peer())) throw new IllegalArgumentException();
        var rows=store.page(c.id(),cursor==null?Long.MAX_VALUE:Long.parseLong(cursor));
        return new Page(rows.stream().limit(50).map(this::display).toList(),rows.size()>50?Long.toString(rows.get(49).seq()):null,
                false,anchor==null?null:display(store.message(c.id(),anchor)),"cache");
    }

    // No directory or general history grant. Only admitted images in this paired conversation are addressable.
    private boolean current(Connection c,Query q) {
        return q.kind()==Kind.MEDIA && q.receivedSender()!=null && q.receivedSender().equals(q.thread())
                && channels.permissions(c.ownerId(),c.id()).filter(g->g.version()==c.version() && g.mediaRead()).isPresent()
                && channels.ownerLink(c.ownerId(),c.id()).filter(l->l.identifies(q.thread()) && q.thread().equals(l.threadId())).isPresent();
    }
    public JsonNode fetch(Connection c,Query q) {
        if (!current(c,q)) throw new IllegalArgumentException();
        return json.createObjectNode().put("threadId",q.thread()).put("id",q.message()).put("kind","jpeg");
    }
    public List<String> inspect(Connection c,Query q,ObjectNode result,boolean vision) {
        var row=store.message(c.id(),q.message());
        if (row==null || row.outgoing() || row.image()==null || !current(c,q)) throw new IllegalArgumentException();
        var item=json.readTree(vault.open(ClawBotApi.key(c)+":"+row.id()+":image",row.image()));
        var data=reader.read(c.ownerId(),"jpeg",media.image(item),0,vision,false,
                ()->current(c,q) && row.equals(store.message(c.id(),q.message())));
        result.set("contentEvidence",data.evidence());
        return data.images();
    }
}
