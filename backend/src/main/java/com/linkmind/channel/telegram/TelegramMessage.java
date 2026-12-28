package com.linkmind.channel.telegram;

import com.linkmind.channel.ChannelEndpoint.Quote;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.ChannelMapper.Trigger;
import tools.jackson.databind.JsonNode;

import java.time.*;
import java.util.HashMap;
import java.util.Map;

record TelegramMessage(String thread,String kind,String title,String id,String sender,String senderName,
                       String text,OffsetDateTime occurredAt,Trigger trigger,String referenceServerId,
                       Quote reply,boolean mentionsOthers,Map<String,Long> targets,String media,String file,boolean spoken,String filename,String caption) implements ChannelInbox.Incoming {
    public boolean image() { return file!=null && media!=null && com.linkmind.media.MediaReader.IMAGES.contains(media); }
    public boolean attachment() { return file!=null && !spoken && !image(); }
    public boolean verifiedSender() { return true; }
    public String quote() { return reply==null ? null : reply.text(); }
    public String serverId() { return id; }

    TelegramMessage transcript(String body) {
        return new TelegramMessage(thread,kind,title,id,sender,senderName,body,occurredAt,trigger,referenceServerId,
                reply,mentionsOthers,targets,media,file,spoken,filename,caption);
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
        var attachment=attachment(m);
        String media=attachment==null?null:attachment.kind();
        String file=attachment==null?null:attachment.id();
        int seconds=m.path("voice").path("duration").asInt(-1);
        boolean spoken=file!=null && seconds>=0 && seconds<30 && text.isBlank();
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
        String name=name(from,sender);
        String title=group ? m.path("chat").path("title").asString(thread) : name;
        if (title.isBlank() || title.indexOf(0)>=0 || title.length()>200) title=thread;
        if (thread.contains(":")) title+=" · #"+thread.substring(thread.indexOf(':')+1);
        boolean mention=false,others=false;
        var targets=new HashMap<String,Long>();
        for (var entity:m.path(m.has("text")?"entities":"caption_entities")) {
            String type=entity.path("type").asString("");
            if (!type.equals("mention") && !type.equals("text_mention")) continue;
            // Bot API offsets and Java strings both use UTF-16 code units.
            int start=entity.path("offset").asInt(-1),length=entity.path("length").asInt(0);
            if (start<0 || length<=0 || start>caption.length()-length) return null;
            boolean self=type.equals("mention") ? caption.substring(start,start+length).equalsIgnoreCase("@"+c.ownUsername())
                    : c.accountId().equals(entity.path("user").path("id").asString(""));
            if (self) mention=true;
            else {
                others=true;
                // Usernames are resolved by Telegram. Only native text mentions carry an ID.
                var user=entity.path("user");
                long id=user.path("id").asLong(0);
                if (group && type.equals("text_mention") && id>0 && !user.hasNonNull("username")) {
                    String label=name(user,"");
                    String visible=caption.substring(start,start+length);
                    if (!label.isBlank() && (visible.equals(label) || visible.equals("@"+label)))
                        targets.merge("@"+label,id,(a,b)->a.equals(b) ? a : 0L);
                }
            }
        }
        targets.values().removeIf(id->id==0);
        Trigger trigger=!group ? Trigger.DIRECT : mention ? Trigger.MENTION : Trigger.OBSERVE;
        String ref=null;
        Quote quote=null;
        var reply=m.path("reply_to_message");
        boolean followable=!m.hasNonNull("external_reply") && !m.hasNonNull("quote");
        if (reply.isObject() || !followable) {
            // Keep a missing quote distinct from an unquoted owner confirmation.
            quote=new Quote("","","","[引用内容不可用]");
            followable=false;
            long id=reply.path("message_id").asLong(0);
            if (id>0 && id!=message && !m.hasNonNull("external_reply") && thread.equals(thread(reply))) {
                String original=Long.toString(id);
                var writer=reply.path("from");
                boolean own=c.accountId().equals(writer.path("id").asString("")) && !reply.hasNonNull("sender_chat");
                String speech=group && own ? mapper.groupSpeech(c.ownerId(),c.id(),thread,original).orElse(null) : null;
                String body=speech!=null ? speech : excerpt(reply,m.path("quote"));
                if (body!=null) {
                    quote=new Quote(original,name(writer,""),own?"outgoing":"incoming",body);
                    followable=!own && writer.path("id").asLong(0)>0 && !reply.hasNonNull("sender_chat");
                }
                // Only the direct parent's receipt can authenticate a reply to this assistant.
                if (speech!=null) {
                    ref=original;
                    if (!mention) trigger=Trigger.QUOTE;
                }
            }
        }
        if (group && trigger==Trigger.OBSERVE && !others && followable) {
            ref=mapper.continuation(c.ownerId(),c.id(),thread,null).orElse(null);
            if (ref!=null) trigger=Trigger.FOLLOW_UP;
        }
        return new TelegramMessage(thread,group?"group":"direct",title,Long.toString(message),sender,name,text,
                Instant.ofEpochSecond(date).atOffset(ZoneOffset.UTC),trigger,ref,quote,others,Map.copyOf(targets),media,file,spoken,attachment==null?null:attachment.name(),file==null?null:caption);
    }

    record File(String id,String kind,String name) {}
    static File attachment(JsonNode m) {
        for (String key:java.util.List.of("photo","voice","audio","video","video_note","animation","document")) {
            var part=m.path(key);
            if (part.isArray() && !part.isEmpty()) part=part.get(part.size()-1);
            String id=part.path("file_id").asString("");
            if (id.isBlank() || id.length()>4096 || id.indexOf(0)>=0) continue;
            String name=part.path("file_name").asString("");
            String format=com.linkmind.media.MediaFormat.kind(name,part.path("mime_type").asString(""));
            String kind=switch (key) {
                case "photo" -> "jpeg";
                case "voice" -> "ogg";
                case "video","video_note","animation" -> "gif".equals(format)?"gif":"mp4";
                case "audio" -> java.util.Set.of("m4a","ogg","wav","webm").contains(format)?format:"mp3";
                default -> com.linkmind.media.MediaReader.TYPES.contains(format)?format:"file";
            };
            return new File(id,kind,com.linkmind.channel.ChannelEndpoint.Attachment.of(kind,name).name());
        }
        return null;
    }

    private static String name(JsonNode from,String fallback) {
        String name=(from.path("first_name").asString("")+" "+from.path("last_name").asString("")).strip();
        return name.isBlank() || name.indexOf(0)>=0 || name.length()>200 ? fallback : name;
    }

    private static String excerpt(JsonNode reply,JsonNode selection) {
        String text=reply.path("text").asString(reply.path("caption").asString(""));
        if (text.indexOf(0)>=0 || text.length()>16384 || ChannelInbox.linkCode(text.strip())) return null;
        String selected=selection.path("text").asString("");
        if (!selected.isBlank() && text.contains(selected)) text=selected;
        if (!text.isBlank()) return text.codePointCount(0,text.length())<=4000 ? text : text.substring(0,text.offsetByCodePoints(0,4000));
        if (reply.hasNonNull("photo")) return "[引用图片]";
        if (reply.hasNonNull("document")) return "[引用文件]";
        if (reply.hasNonNull("voice")) return "[引用语音]";
        if (reply.hasNonNull("video")) return "[引用视频]";
        return null;
    }
}
