package com.linkmind.channel.telegram;

import com.linkmind.Sha256;
import com.linkmind.channel.*;
import com.linkmind.voice.Wave;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.ChannelMapper.Inbound;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.media.MediaMapper;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.*;
import java.util.LinkedHashSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;

@Service
record TelegramDelivery(ChannelMapper channels,ChannelInbox inbox,OwnerContact contact,TelegramStore store,
                        TelegramApi api,NoticeMapper notices,NoticeService instructions,ObjectMapper json,
                        MediaMapper media,TelegramMedia materials,ChannelVoice voice) implements ChannelEndpoint.ManualDelivery {
    private static final DeliveryReceipt FAILED=new DeliveryReceipt("FAILED",null,null,null);

    public int limit() { return 4096; }
    public int fileLimit(Connection c) { return 20*1024*1024; }
    public DeliveryReceipt sendFile(Connection c,UUID operation,String thread,MediaMapper.Artifact file,BooleanSupplier current) {
        return send(c,thread,payload(thread,"",null,null),file,current);
    }
    public String block() { return null; }
    public boolean available(Connection c,String thread) {
        return channels.connection(c.ownerId(),c.id()).filter(row->row.enabled() && row.version()==c.version()
                && "telegram".equals(row.application()) && row.accountId().equals(c.accountId())).isPresent()
                && channels.thread(c.ownerId(),c.id(),thread).filter(ChannelMapper.Thread::available).isPresent();
    }

    boolean source(Connection c,String thread,String id,String sender,String text) {
        if (id==null || !id.matches("[1-9][0-9]{0,17}")) return false;
        var row=store.message(c.id(),thread,Long.parseLong(id));
        return row!=null && !row.outgoing() && row.sender().equals(sender) && materials.matches(c,row,text);
    }

    void run(Connection c) {
        // Bot API has no lookup by client operation ID. An uncertain send must never become a retry.
        for (var event:channels.unsettled(c)) {
            if (channels.checkReply(event.id(),event.sendState())==1 && "DISPATCHED".equals(event.sendState()))
                inbox.receipt(event.id(),DeliveryReceipt.UNKNOWN);
        }
        for (var event:channels.queued(c)) if (channels.checkReply(event.id(),"QUEUED")==1) reply(c,event);
        for (var n:notices.outbox(c.ownerId(),c.id())) {
            if (notices.check(n.id(),n.version())!=1) continue;
            if ("DISPATCHED".equals(n.state())) instructions.receipt(n.id(),DeliveryReceipt.UNKNOWN);
            if (!"READY".equals(n.state())) continue;
            var composition=json.readTree(n.composition());
            if (!"TEXT".equals(composition.path("kind").asString("")) || composition.hasNonNull("replyTo")
                    || !composition.path("mentions").isEmpty() || n.output()==null || !available(c,n.threadId())) {
                notices.cancel(n.id(),n.version());
                continue;
            }
            var text=n.text(ChannelText.PLAIN_TEXT);
            var body=payload(n.threadId(),text,null,null);
            if (instructions.claim(c,n,json.writeValueAsString(body)))
                instructions.receipt(n.id(),send(c,n.threadId(),body,()->instructions.currentDispatch(c,n)));
        }
        for (var n:channels.workNotices(c)) {
            if (channels.checkWorkNotice(n.id(),n.state())!=1) continue;
            if ("DISPATCHED".equals(n.state())) channels.workNoticeState(n.id(),"UNKNOWN",null,null);
            if (!"QUEUED".equals(n.state())) continue;
            if (!contact.validSource(c,n) || n.text()==null || !available(c,n.threadId())) {
                channels.cancelQueuedWorkNotice(n.id());
                continue;
            }
            var text=plain(n.text());
            var body=payload(n.threadId(),text,null,null);
            if (n.questionEvent()==null && n.questionRoute()==null && voice.start(c,ChannelVoice.work(n),
                    text,true,()->contact.validSource(c,n) && available(c,n.threadId()),new VoiceNote(body))) continue;
            if (!inbox.claimWorkNotice(c,n.id())) continue;
            var r=send(c,n.threadId(),body,()->inbox.currentReply(c,n.id(),true) && contact.validSource(c,n));
            channels.workNoticeState(n.id(),r.state(),r.sendId(),r.serverId());
        }
    }

    private String plain(String text) { return ChannelText.PLAIN_TEXT.render(text,16000); }

    private void reply(Connection c,Inbound e) {
        boolean privateReply=e.privateTurnId()!=null;
        String text=privateReply ? channels.privateReply(e.id()).orElse(null) : e.decisionText();
        if (text==null || text.isBlank() || !source(c,e.threadId(),e.messageId(),e.senderId(),e.text())
                || !available(c,e.destination()) || privateReply && !e.senderId().equals(e.destination())) {
            channels.stopQueuedReply(e.id(),"CANCELLED");
            return;
        }
        var file=media.reply(e.id()).orElse(null);
        var original=store.message(c.id(),e.threadId(),Long.parseLong(e.messageId()));
        if (original==null) return;
        String script=plain(text);
        String style=privateReply?null:channels.style(e.id());
        var body=payload(e.destination(),script,style,original);
        if (file==null) {
            boolean spoken="ogg".equals(original.media()) && materials.audio().source(c.ownerId(),c.id(),e.threadId(),e.messageId()).isPresent();
            if (voice.start(c,voice.reply(e,spoken),script,true,
                    ()->available(c,e.destination()) && source(c,e.threadId(),e.messageId(),e.senderId(),e.text()),
                    new VoiceNote(body))) return;
            body.putObject("link_preview_options").put("is_disabled",true);
        }
        if (inbox.claimSend(c,e.id())) {
            var receipt=send(c,e.destination(),body,file,()->inbox.currentReply(c,e.id(),false)
                    && source(c,e.threadId(),e.messageId(),e.senderId(),e.text()));
            String detail=receipt.evidence()==null ? null : json.readTree(receipt.evidence()).path("detail").asString(null);
            inbox.receipt(e.id(),receipt,detail);
        }
    }

    // Telegram uploads the recording in the send itself. Only this claim holds the audio in memory.
    private final class VoiceNote implements ChannelVoice.Transport {
        private final ObjectNode body;
        private byte[] audio;

        VoiceNote(ObjectNode body) { this.body=body; }

        public boolean supportsCopy() { return body.path("text").asString().length()<=limit(); }

        public ChannelVoice.Audio prepare(Connection c,Wave recording) {
            try {
                audio=materials.reader().worker().opus(recording);
            } catch (IllegalStateException unavailable) { throw new IllegalArgumentException(); }
            var digest=Sha256.hex(audio);
            return new ChannelVoice.Audio("sha256:"+digest,digest);
        }

        public DeliveryReceipt exchange(Connection c,VoiceParts.Part part,boolean submit) {
            if (!submit || audio==null) return DeliveryReceipt.UNKNOWN;
            var receipt=sendPart(c,part);
            if (!"ACCEPTED".equals(receipt.state())) voice.parts().stop(part.operation());
            return receipt;
        }

        private DeliveryReceipt sendPart(Connection c,VoiceParts.Part part) {
            if (part.source()==null) return send(c,part.thread(),body,()->available(c,part.thread()));
            if (!Sha256.hex(audio).equals(part.digest()) || !available(c,part.thread())) return FAILED;
            var fields=voiceFields(body);
            if (fields.path("text").asString("").length()>1024) return FAILED;
            try {
                var result=api.voice(c,fields,audio);
                var nativeVoice=result.path("voice");
                String file=nativeVoice.path("file_id").asString("");
                if (!matches(c,part.thread(),result) || !nativeVoice.path("file_id").isString() || file.isBlank()
                        || !nativeVoice.path("duration").isIntegralNumber() || nativeVoice.path("duration").asInt(-1)<0
                        || !fields.path("text").asString("").equals(result.path("caption").asString("")))
                    return DeliveryReceipt.UNKNOWN;
                long id=result.path("message_id").asLong();
                save(c,part.thread(),fields,result,part.body(),"ogg",file);
                var evidence=json.createObjectNode().put("verified",1);
                evidence.putArray("items").addObject().put("index",0).put("state","accepted").put("serverId",Long.toString(id));
                return new DeliveryReceipt("ACCEPTED",null,Long.toString(id),evidence.toString());
            } catch (TelegramApi.Failure failure) { return failureReceipt(failure); }
        }
    }

    // Preserve native mention targets without copying the spoken script into the caption.
    ObjectNode voiceFields(ObjectNode body) {
        var fields=body.deepCopy();
        fields.remove("text");
        fields.remove("entities");
        String text=body.path("text").asString();
        var caption=new StringBuilder();
        for (var entity:body.path("entities")) {
            int start=entity.path("offset").asInt(),length=entity.path("length").asInt();
            if (!caption.isEmpty()) caption.append(' ');
            fields.withArray("entities").add(((ObjectNode)entity.deepCopy()).put("offset",caption.length()));
            caption.append(text,start,start+length);
        }
        if (!caption.isEmpty()) fields.put("text",caption.toString());
        return fields;
    }

    ObjectNode payload(String thread,String text,String style,TelegramStore.Row original) {
        var target=thread.split(":");
        var body=json.createObjectNode().put("chat_id",Long.parseLong(target[0]));
        if (target.length==2) body.put("message_thread_id",Integer.parseInt(target[1]));
        if ("QUOTE".equals(style) || "QUOTE_AND_MENTION".equals(style))
            body.putObject("reply_parameters").put("message_id",original.id()).put("allow_sending_without_reply",false);
        int start=0;
        if ("MENTION".equals(style) || "QUOTE_AND_MENTION".equals(style)) {
            String prefix="@"+original.name();
            link(body,0,prefix.length(),original.sender());
            start=prefix.length()+1;
            text=prefix+" "+text;
        }
        if (original!=null && thread.startsWith("-") && thread.equals(original.thread()) && original.context()!=null)
            linkTargets(body,text,start,json.readTree(original.context()).path("targets"));
        return body.put("text",text);
    }

    // Only the current message can supply native IDs. The model chooses whom to address in the text.
    private void linkTargets(ObjectNode body,String text,int start,JsonNode targets) {
        if (!targets.isObject() || targets.isEmpty()) return;
        for (int pos=text.indexOf('@',start);pos>=0;pos=text.indexOf('@',pos+1)) {
            if (pos>0 && !Character.isWhitespace(text.charAt(pos-1))) continue;
            String match=null;
            for (var label:targets.propertyNames()) {
                int end=pos+label.length();
                if (text.startsWith(label,pos) && (end==text.length() || Character.isWhitespace(text.charAt(end)))
                        && (match==null || label.length()>match.length())) match=label;
            }
            if (match!=null) {
                link(body,pos,match.length(),targets.get(match).asString());
                pos+=match.length()-1;
            }
        }
    }

    private void link(ObjectNode body,int offset,int length,String user) {
        body.withArray("entities").addObject().put("type","text_link").put("offset",offset).put("length",length)
                .put("url","tg://user?id="+user);
    }

    // Telegram parses @usernames itself. A submitted "mention" entity is ignored by Bot API.
    String mentionEvidence(JsonNode result,String text,boolean caption) {
        var names=new LinkedHashSet<String>();
        for (var entity:result.path(caption?"caption_entities":"entities")) {
            int start=entity.path("offset").asInt(-1),length=entity.path("length").asInt(0);
            if (start<0 || length<=0 || start>text.length()-length) continue;
            String value=text.substring(start,start+length);
            String type=entity.path("type").asString("");
            if (("mention".equals(type) && value.startsWith("@")) ||
                    ("text_mention".equals(type) && entity.path("user").path("id").asLong(0)>0)) names.add(value);
        }
        if (names.isEmpty()) return null;
        return json.createObjectNode().put("detail","Telegram 已识别提及 "+String.join("、",names)).toString();
    }

    public DeliveryReceipt sendText(Connection c,UUID operation,String thread,String text,BooleanSupplier current) {
        return text==null ? DeliveryReceipt.UNKNOWN : send(c,thread,payload(thread,text,null,null),current);
    }

    private DeliveryReceipt send(Connection c,String thread,ObjectNode body,BooleanSupplier current) {
        return send(c,thread,body,null,current);
    }

    private DeliveryReceipt send(Connection c,String thread,ObjectNode body,MediaMapper.Artifact file,BooleanSupplier current) {
        String text=body.path("text").asString();
        if ((file==null && text.isBlank()) || text.length()>(file==null?limit():1024)) return FAILED;
        if (!available(c,thread) || !current.getAsBoolean()) return new DeliveryReceipt("CANCELLED",null,null,null);
        try {
            var result=file==null ? api.call(c,"sendMessage",body) : api.upload(c,body,file);
            if (!matches(c,thread,result)
                    || (file!=null && (!result.has(TelegramApi.field(file)) || TelegramMessage.attachment(result)==null))
                    || !text.equals(result.path(file==null?"text":"caption").asString(""))) return DeliveryReceipt.UNKNOWN;
            save(c,thread,body,result,text,null,null);
            return new DeliveryReceipt("ACCEPTED",null,result.path("message_id").asString(),mentionEvidence(result,text,file!=null));
        } catch (TelegramApi.Failure failure) { return failureReceipt(failure); }
    }

    private DeliveryReceipt failureReceipt(TelegramApi.Failure failure) {
        return failure.code>=400 && failure.code<500 ? FAILED : DeliveryReceipt.UNKNOWN;
    }

    private boolean matches(Connection c,String thread,JsonNode result) {
        return result.path("message_id").asLong(0)>0 && thread.equals(TelegramMessage.thread(result))
                && c.accountId().equals(result.path("from").path("id").asString(""));
    }

    private void save(Connection c,String thread,ObjectNode body,JsonNode result,String text,String kind,String file) {
        long id=result.path("message_id").asLong();
        var date=Instant.ofEpochSecond(result.path("date").asLong(0)).atOffset(ZoneOffset.UTC);
        long parent=body.path("reply_parameters").path("message_id").asLong(0);
        var source=parent>0 ? store.message(c.id(),thread,parent) : null;
        var quote=source==null ? null : new ChannelEndpoint.Quote(Long.toString(parent),source.name(),"incoming",source.text());
        var attachment=TelegramMessage.attachment(result);
        if (attachment!=null) {
            kind=attachment.kind();
            file=attachment.id();
        }
        String context=materials.context(quote,java.util.Map.of(),attachment==null?null:attachment.name(),text);
        if (text.isBlank() && attachment!=null) text="[附件] "+attachment.name();
        store.add(c.id(),new TelegramStore.Row(thread,id,c.accountId(),c.ownUsername(),text,date,true,kind,file,context));
    }
}
