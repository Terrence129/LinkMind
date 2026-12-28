package com.linkmind.channel.clawbot;

import com.linkmind.channel.*;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.media.MediaMapper;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.function.BooleanSupplier;

@Component
record ClawBotDelivery(ChannelMapper channels,ChannelInbox inbox,ClawBotStore store,ClawBotApi api,
                       ConnectorVault vault,ObjectMapper json,OwnerContact contact,NoticeMapper notices,
                       NoticeService instructions,MediaMapper artifacts,ClawBotMedia media,ClawBotArchive archive) implements ChannelEndpoint.ManualDelivery {
    private static final DeliveryReceipt CANCELLED=new DeliveryReceipt("CANCELLED",null,null,null);
    private static final DeliveryReceipt FAILED=new DeliveryReceipt("FAILED",null,null,null);

    public String block() { return null; }
    public int limit() { return 4000; }
    public int fileLimit(Connection c) { return ClawBotMedia.MAX; }
    public DeliveryReceipt sendFile(Connection c,UUID operation,String thread,MediaMapper.Artifact file,BooleanSupplier current) {
        var a=store.account(c.id());
        return a==null ? CANCELLED : send(c,operation,thread,null,file,store.recent(c.id(),a.since()),current);
    }
    boolean paired(Connection c,String peer) {
        return channels.ownerLink(c.ownerId(),c.id()).filter(link->link.identifies(peer) && peer.equals(link.threadId())).isPresent();
    }
    ClawBotStore.Row source(Connection c,ChannelMapper.Inbound e) {
        if (!e.ownerTurn() || !e.senderId().equals(e.threadId()) || !available(c,e.threadId())) return null;
        var row=store.message(c.id(),e.messageId());
        return row!=null && !row.outgoing() && row.text().equals(e.text()) ? row : null;
    }
    public boolean available(Connection c,String thread) {
        var a=store.account(c.id());
        return a!=null && a.peer().equals(thread) && paired(c,thread)
                && channels.connection(c.ownerId(),c.id()).filter(r->r.enabled() && r.version()==c.version()
                    && "clawbot".equals(r.application()) && c.accountId().equals(r.accountId())).isPresent()
                && channels.thread(c.ownerId(),c.id(),thread).filter(ChannelMapper.Thread::available).isPresent();
    }

    void run(Connection c) {
        // A response already saved locally is recoverable. There is no remote lookup by client_id.
        for (var e:channels.unsettled(c)) {
            if (channels.checkReply(e.id(),e.sendState())==1 && "DISPATCHED".equals(e.sendState()))
                inbox.receipt(e.id(),saved(c,e.id(),artifacts.reply(e.id()).isPresent()));
        }
        for (var e:channels.queued(c)) if (channels.checkReply(e.id(),"QUEUED")==1) {
            var original=source(c,e);
            if (original==null || !e.threadId().equals(e.destination()) || e.decisionText()==null) {
                channels.stopQueuedReply(e.id(),"CANCELLED");
                continue;
            }
            var file=artifacts.reply(e.id()).orElse(null);
            String text=ChannelText.PLAIN_TEXT.render(e.decisionText(),16000);
            if (!inbox.claimSend(c,e.id())) continue;
            var receipt=send(c,e.id(),e.threadId(),text,file,original,()->inbox.currentReply(c,e.id(),false));
            inbox.receipt(e.id(),receipt,receipt.evidence());
        }
        for (var n:notices.outbox(c.ownerId(),c.id())) {
            if (notices.check(n.id(),n.version())!=1) continue;
            if ("DISPATCHED".equals(n.state())) instructions.receipt(n.id(),saved(c,n.id(),false));
            if (!"READY".equals(n.state())) continue;
            var data=json.readTree(n.composition());
            if (!"TEXT".equals(data.path("kind").asString("")) || data.hasNonNull("replyTo")
                    || !data.path("mentions").isEmpty() || n.output()==null || !available(c,n.threadId())) {
                notices.cancel(n.id(),n.version());
                continue;
            }
            String text=n.text(ChannelText.PLAIN_TEXT);
            var payload=json.createObjectNode().put("to_user_id",n.threadId()).put("text",text);
            if (instructions.claim(c,n,payload.toString()))
                instructions.receipt(n.id(),sendText(c,n.id(),n.threadId(),text,()->instructions.currentDispatch(c,n)));
        }
        for (var n:channels.workNotices(c)) {
            if (channels.checkWorkNotice(n.id(),n.state())!=1) continue;
            DeliveryReceipt result;
            if ("DISPATCHED".equals(n.state())) result=saved(c,n.id(),false);
            else if ("QUEUED".equals(n.state())) {
                if (n.text()==null || !contact.validSource(c,n) || !available(c,n.threadId())) {
                    channels.cancelQueuedWorkNotice(n.id());
                    continue;
                }
                if (!inbox.claimWorkNotice(c,n.id())) continue;
                result=sendText(c,n.id(),n.threadId(),ChannelText.PLAIN_TEXT.render(n.text(),16000),
                        ()->inbox.currentReply(c,n.id(),true) && contact.validSource(c,n));
            } else continue;
            channels.workNoticeState(n.id(),result.state(),result.sendId(),result.serverId());
        }
    }

    private DeliveryReceipt saved(Connection c,UUID operation,boolean attachment) {
        String client=operation+(attachment?"-file":"");
        String server=store.receipt(c.id(),client);
        return server==null?DeliveryReceipt.UNKNOWN:new DeliveryReceipt("ACCEPTED",client,server,null);
    }

    public DeliveryReceipt sendText(Connection c,UUID operation,String thread,String text,BooleanSupplier current) {
        if (text==null) return saved(c,operation,false);
        var a=store.account(c.id());
        return a==null ? CANCELLED : send(c,operation,thread,text,null,store.recent(c.id(),a.since()),current);
    }

    private DeliveryReceipt send(Connection c,UUID operation,String target,String text,MediaMapper.Artifact file,
                                 ClawBotStore.Row source,BooleanSupplier current) {
        var account=store.account(c.id());
        if (account==null || !available(c,target) || !current.getAsBoolean()) return CANCELLED;
        if (source==null || source.context()==null || (text==null ? file==null : text.isBlank())) return FAILED;
        BooleanSupplier valid=()->available(c,target) && current.getAsBoolean() && source.equals(store.message(c.id(),source.id()));
        String token=vault.open(ClawBotApi.key(c)+":"+source.id()+":context",source.context());
        // iLink requires separate sends for text and a generated attachment. Keep each receipt.
        DeliveryReceipt first=null;
        if (text!=null) {
            var item=json.createObjectNode().put("type",1);
            item.putObject("text_item").put("text",text);
            first=submit(c,account,operation.toString(),token,item,text,valid);
            if (file==null || !"ACCEPTED".equals(first.state())) return first;
        }
        DeliveryReceipt second;
        try {
            var part=media.prepare(c,account,file,valid);
            second=part==null ? CANCELLED : submit(c,account,first==null?operation.toString():operation+"-file",token,part,"[附件] "+file.name(),valid);
        } catch (ClawBotApi.Failure | IllegalArgumentException failure) { second=FAILED; }
        if (first==null || "ACCEPTED".equals(second.state())) return second;
        return new DeliveryReceipt("UNKNOWN",null,first.serverId(),"文字已发送，附件"+switch(second.state()) {
            case "FAILED" -> "发送失败";
            case "CANCELLED" -> "已取消";
            default -> "结果待核对";
        });
    }

    private DeliveryReceipt submit(Connection c,ClawBotStore.Account a,String client,String context,JsonNode item,
                                   String display,BooleanSupplier current) {
        var body=json.createObjectNode();
        body.putObject("msg").put("from_user_id","").put("to_user_id",a.peer()).put("client_id",client)
                .put("message_type",2).put("message_state",2).put("context_token",context).putArray("item_list").add(item);
        if (!current.getAsBoolean()) return CANCELLED;
        try {
            var result=api.call(c,a,"sendmessage",body);
            if (ClawBotApi.error(result)!=0) return FAILED;
            String id=result.path("message_id").asString("");
            var part=ClawBotMedia.part(item);
            if (!id.matches("[1-9][0-9]{0,19}") || !client.equals(result.path("client_id").asString(client))
                    || !a.peer().equals(result.path("to_user_id").asString(a.peer()))
                    || store.sent(c.id(),client,id,display,part==null?null:archive.seal(c,id,"",java.util.List.of(part)))!=1) return DeliveryReceipt.UNKNOWN;
            return new DeliveryReceipt("ACCEPTED",client,id,null);
        } catch (ClawBotApi.Failure failure) {
            return failure.code>=400 && failure.code<500 ? FAILED : DeliveryReceipt.UNKNOWN;
        }
    }
}
