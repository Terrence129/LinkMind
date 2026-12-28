package com.linkmind.channel.douyin;

import com.linkmind.channel.ChannelEndpoint;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.Set;

record DouyinMessage(String thread, String kind, String title, String id, String sender, String text,
                     OffsetDateTime occurredAt, ChannelMapper.Trigger trigger, ChannelEndpoint.Share share, String senderName,
                     String referenceServerId, String quote, boolean mentionsOthers, boolean image, boolean attachment)
        implements ChannelInbox.Incoming {
    public boolean verifiedSender() { return true; }
    public String serverId() { return id; }

    static DouyinMessage read(JsonNode event, ChannelMapper.Connection connection, ChannelMapper mapper) {
        String thread=event.path("thread").asString("");
        String sender=event.path("sender").asString("");
        String id=event.path("id").asString("");
        String title=event.path("title").asString("");
        String kind=event.path("kind").asString("");
        String text=event.path("text").asString("");
        if (!thread.matches("[0-9:_-]{1,128}") || !Set.of("direct","group").contains(kind)
                || !sender.matches("[1-9][0-9]{0,39}") || !id.matches("[1-9][0-9]{0,39}")
                || sender.equals(connection.accountId()) || sender.equals(connection.ownUsername())
                || event.path("outgoing").asBoolean(true) || event.path("incomplete").asBoolean(false)
                || text.isBlank() || text.length()>16000 || text.indexOf(0)>=0 || title.isBlank()) return null;
        var share=share(event);
        if (event.has("share") && share==null) return null;
        var trigger="direct".equals(kind) ? ChannelMapper.Trigger.DIRECT :
                share==null && event.path("mentioned").asBoolean(false) ? ChannelMapper.Trigger.MENTION : ChannelMapper.Trigger.OBSERVE;
        String reference=null,quote=null;
        boolean others=event.path("mentionsOthers").asBoolean(false);
        boolean group="group".equals(kind) && share==null;
        if (event.has("reference")) {
            String server=event.path("reference").asString("");
            if (server.matches("[1-9][0-9]{0,39}")) {
                if (group) quote=mapper.groupSpeech(connection.ownerId(),connection.id(),thread,server).orElse(null);
                if (quote==null) quote="[引用消息 ID "+server+"]";
                else {
                    reference=server;
                    if (trigger!=ChannelMapper.Trigger.MENTION) trigger=ChannelMapper.Trigger.QUOTE;
                }
            }
        } else if (group && !others && trigger==ChannelMapper.Trigger.OBSERVE) {
            reference=mapper.continuation(connection.ownerId(),connection.id(),thread,null).orElse(null);
            if (reference!=null) trigger=ChannelMapper.Trigger.FOLLOW_UP;
        }
        return new DouyinMessage(thread,kind,title,id,sender,text,OffsetDateTime.parse(event.path("createdAt").asString()),trigger,share,
                event.path("displayName").asString(""),reference,quote,others,"image".equals(event.path("media").asString("")),
                Set.of("audio","file","video").contains(event.path("media").asString("")));
    }

    static ChannelEndpoint.Attachment attachment(JsonNode event) {
        String type=event.path("media").asString("");
        if (!Set.of("image","audio","file","video").contains(type)) return null;
        String name=event.path("name").asString("");
        return ChannelEndpoint.Attachment.of("file".equals(type)?com.linkmind.media.MediaFormat.kind(name,""):type,name);
    }

    static ChannelEndpoint.Share share(JsonNode event) {
        var value=event.path("share");
        if (!value.isObject() || !value.path("id").isString()) return null;
        String id=value.path("id").asString("");
        String author=value.path("author").asString("");
        String title=value.path("title").asString("");
        if (!id.matches("[1-9][0-9]{0,39}") || title.length()>512 || title.indexOf(0)>=0) return null;
        return new ChannelEndpoint.Share(id,title,author.matches("[1-9][0-9]{0,39}")?author:"");
    }
}
