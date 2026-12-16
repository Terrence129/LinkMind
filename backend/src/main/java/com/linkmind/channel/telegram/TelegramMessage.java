package com.linkmind.channel.telegram;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.ChannelMapper.Trigger;
import tools.jackson.databind.JsonNode;

import java.time.*;

record TelegramMessage(String thread,String kind,String title,String id,String sender,String senderName,
                       String text,OffsetDateTime occurredAt,Trigger trigger,String referenceServerId,
                       String quote,boolean mentionsOthers,String media,String file,boolean spoken) implements ChannelInbox.Incoming {
    public boolean verifiedSender() { return true; }
    public String serverId() { return id; }

    TelegramMessage transcript(String body) {
        return new TelegramMessage(thread,kind,title,id,sender,senderName,body,occurredAt,trigger,referenceServerId,
                quote,mentionsOthers,media,file,spoken);
    }

    static String thread(JsonNode m) {
        var chat=m.path("chat");
        long id=chat.path("id").asLong(0);
        if ("private".equals(chat.path("type").asString("")))
            return id>0 && !m.hasNonNull("message_thread_id") ? Long.toString(id) : null;
        if (id>=0 || !java.util.Set.of("group","supergroup").contains(chat.path("type").asString(""))) return null;
        if (!m.path("is_topic_message").asBoolean(false) && !chat.path("is_forum").asBoolean(false)) return Long.toString(id);
        int topic=m.path("message_thread_id").asInt(0);
        return topic>0 ? id+":"+topic : null;
    }

    static TelegramMessage read(JsonNode m,Connection c,ChannelMapper mapper) {
        String thread=thread(m);
        var from=m.path("from");
        long author=from.path("id").asLong(0);
        long message=m.path("message_id").asLong(0);
        long date=m.path("date").asLong(0);
        String text=m.path("text").asString(m.path("caption").asString(""));
        String media=null,file=null;
        boolean spoken=false;
        var photos=m.path("photo");
        if (photos.isArray() && !photos.isEmpty()) {
            media="jpeg";
            file=photos.get(photos.size()-1).path("file_id").asString(null);
        } else if (m.has("document")) {
            var doc=m.path("document");
            String name=doc.path("file_name").asString("");
            String ext=name.substring(name.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT);
            if (com.linkmind.media.MediaReader.TYPES.contains(ext)) {
                file=doc.path("file_id").asString(null);
                media=ext;
            }
        } else if (m.has("voice")) {
            var voice=m.path("voice");
            media="ogg";
            file=voice.path("file_id").asString(null);
            int seconds=voice.path("duration").asInt(-1);
            spoken=seconds>=0 && seconds<30 && text.isBlank();
        }
        String caption=text;
        if (file!=null && ChannelInbox.linkCode(caption.strip())) return null;
        if (file!=null && !spoken) text="[附件 "+media+" · 消息 "+message+"] "+text;
        if (spoken) text="[语音]";
        if (thread==null || author<=0 || message<=0 || date<=0 || from.path("is_bot").asBoolean(true)
                || m.hasNonNull("sender_chat") || m.hasNonNull("via_bot") || m.hasNonNull("forward_origin")
                || m.hasNonNull("business_connection_id") || m.hasNonNull("guest_bot_caller_user")
                || text.isBlank() || text.length()>16000 || text.indexOf(0)>=0) return null;
        boolean group=thread.startsWith("-");
        String sender=Long.toString(author);
        if (!group && !sender.equals(thread)) return null;
        String name=(from.path("first_name").asString("")+" "+from.path("last_name").asString("")).strip();
        if (name.isBlank() || name.indexOf(0)>=0 || name.length()>200) name=sender;
        String title=group ? m.path("chat").path("title").asString(thread) : name;
        if (title.isBlank() || title.indexOf(0)>=0 || title.length()>200) title=thread;
        if (thread.contains(":")) title+=" · #"+thread.substring(thread.indexOf(':')+1);
        boolean mention=false,others=false;
        for (var entity:m.path(m.has("text")?"entities":"caption_entities")) {
            String type=entity.path("type").asString("");
            if (!type.equals("mention") && !type.equals("text_mention")) continue;
            // Bot API offsets and Java strings both use UTF-16 code units.
            int start=entity.path("offset").asInt(-1),length=entity.path("length").asInt(0);
            if (start<0 || length<=0 || start>caption.length()-length) return null;
            boolean self=type.equals("mention") ? caption.substring(start,start+length).equalsIgnoreCase("@"+c.ownUsername())
                    : c.accountId().equals(entity.path("user").path("id").asString(""));
            if (self) mention=true;
            else others=true;
        }
        Trigger trigger=!group ? Trigger.DIRECT : mention ? Trigger.MENTION : Trigger.OBSERVE;
        String ref=null,quote=null;
        var reply=m.path("reply_to_message");
        if (reply.isObject()) {
            String original=reply.path("message_id").asString("");
            if (group && thread.equals(thread(reply)) && c.accountId().equals(reply.path("from").path("id").asString("")))
                quote=mapper.groupSpeech(c.ownerId(),c.id(),thread,original).orElse(null);
            if (quote!=null) {
                ref=original;
                if (!mention) trigger=Trigger.QUOTE;
            } else quote="[引用消息 ID "+original+"]";
        } else if (group && !mention && !others && !m.has("external_reply")) {
            ref=mapper.continuation(c.ownerId(),c.id(),thread,null).orElse(null);
            if (ref!=null) trigger=Trigger.FOLLOW_UP;
        }
        return new TelegramMessage(thread,group?"group":"direct",title,Long.toString(message),sender,name,text,
                Instant.ofEpochSecond(date).atOffset(ZoneOffset.UTC),trigger,ref,quote,others,media,file,spoken);
    }
}
