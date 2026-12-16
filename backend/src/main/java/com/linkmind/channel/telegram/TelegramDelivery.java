package com.linkmind.channel.telegram;

import com.linkmind.channel.*;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.ChannelMapper.Inbound;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.media.MediaMapper;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.*;
import java.util.UUID;
import java.util.function.BooleanSupplier;

@Service
record TelegramDelivery(ChannelMapper channels,ChannelInbox inbox,OwnerContact contact,TelegramStore store,
                        TelegramApi api,NoticeMapper notices,NoticeService instructions,ObjectMapper json,
                        MediaMapper media,TelegramMedia materials) implements ChannelEndpoint.ManualText {
    private static final DeliveryReceipt FAILED=new DeliveryReceipt("FAILED",null,null,null);

    public int limit() { return 4096; }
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
                instructions.receipt(n.id(),send(c,n.threadId(),body,()->channels.automatic(c.id(),n.id()) && notices.current(n.id(),n.version()+1)));
        }
        for (var n:channels.workNotices(c)) {
            if (channels.checkWorkNotice(n.id(),n.state())!=1) continue;
            if ("DISPATCHED".equals(n.state())) channels.workNoticeState(n.id(),"UNKNOWN",null,null);
            if (!"QUEUED".equals(n.state())) continue;
            if (!contact.validSource(c,n) || n.text()==null || !available(c,n.threadId())) {
                channels.cancelQueuedWorkNotice(n.id());
                continue;
            }
            if (!inbox.claimWorkNotice(c,n.id())) continue;
            var r=sendText(c,n.id(),n.threadId(),plain(n.text()),()->inbox.currentReply(c,n.id(),true) && contact.validSource(c,n));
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
        var body=payload(e.destination(),plain(text),privateReply?null:channels.style(e.id()),original);
        if (inbox.claimSend(c,e.id())) {
            var receipt=send(c,e.destination(),body,file,()->inbox.currentReply(c,e.id(),false)
                    && source(c,e.threadId(),e.messageId(),e.senderId(),e.text()));
            inbox.receipt(e.id(),receipt);
        }
    }

    ObjectNode payload(String thread,String text,String style,TelegramStore.Row original) {
        var target=thread.split(":");
        var body=json.createObjectNode().put("chat_id",Long.parseLong(target[0]));
        if (target.length==2) body.put("message_thread_id",Integer.parseInt(target[1]));
        if ("QUOTE".equals(style) || "QUOTE_AND_MENTION".equals(style))
            body.putObject("reply_parameters").put("message_id",original.id()).put("allow_sending_without_reply",false);
        if ("MENTION".equals(style) || "QUOTE_AND_MENTION".equals(style)) {
            String prefix="@"+original.name();
            body.putArray("entities").addObject().put("type","text_link").put("offset",0).put("length",prefix.length())
                    .put("url","tg://user?id="+original.sender());
            text=prefix+" "+text;
        }
        return body.put("text",text);
    }

    public DeliveryReceipt sendText(Connection c,UUID operation,String thread,String text,BooleanSupplier current) {
        return text==null ? DeliveryReceipt.UNKNOWN : send(c,thread,payload(thread,text,null,null),current);
    }

    private DeliveryReceipt send(Connection c,String thread,ObjectNode body,BooleanSupplier current) {
        return send(c,thread,body,null,current);
    }

    private DeliveryReceipt send(Connection c,String thread,ObjectNode body,MediaMapper.Artifact file,BooleanSupplier current) {
        String text=body.path("text").asString();
        if (text.isBlank() || text.length()>(file==null?limit():1024) || !available(c,thread) || !current.getAsBoolean()) return FAILED;
        try {
            var result=file==null ? api.call(c,"sendMessage",body) : api.upload(c,body,file);
            long id=result.path("message_id").asLong(0);
            if (id<=0 || !thread.equals(TelegramMessage.thread(result))
                    || !c.accountId().equals(result.path("from").path("id").asString(""))
                    || (file!=null && !result.has("photo") && !result.has("document"))
                    || !text.equals(result.path(file==null?"text":"caption").asString(""))) return DeliveryReceipt.UNKNOWN;
            var date=Instant.ofEpochSecond(result.path("date").asLong(0)).atOffset(ZoneOffset.UTC);
            store.add(c.id(),new TelegramStore.Row(thread,id,c.accountId(),c.ownUsername(),text,date,true,null,null,null));
            return new DeliveryReceipt("ACCEPTED",null,Long.toString(id),null);
        } catch (TelegramApi.Failure unavailable) {
            return unavailable.code>=400 && unavailable.code<500 ? FAILED : DeliveryReceipt.UNKNOWN;
        }
    }
}
