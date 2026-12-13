package com.linkmind.channel.douyin;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.ChannelMapper.Inbound;
import com.linkmind.channel.ChannelMapper.WorkNotice;
import com.linkmind.channel.ChannelText;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
record DouyinDelivery(ChannelMapper mapper, ChannelInbox inbox, NoticeMapper notices,
                      NoticeService instructions, DouyinProcess child, ObjectMapper json) {
    void run(Connection c) {
        for (var e:mapper.unsettled(c)) {
            if (mapper.checkReply(e.id(),e.sendState())==1) finish(e,submit(c,e.id(),e.destination(),null));
        }
        if (c.enabled()) for (var e:mapper.queued(c)) {
            if (mapper.checkReply(e.id(),e.sendState())==1) reply(c,e);
        }
        for (var n:notices.outbox(c.ownerId(),c.id())) {
            if (notices.check(n.id(),n.version())==1) instruction(c,n);
        }
        for (var n:mapper.workNotices(c)) {
            if (mapper.checkWorkNotice(n.id(),n.state())==1) report(c,n);
        }
    }

    private void finish(Inbound e,DeliveryReceipt r) { mapper.sendState(e.id(),r.state(),r.sendId(),r.serverId()); }

    private void reply(Connection c,Inbound e) {
        String text=e.privateTurnId()==null ? e.decisionText() : mapper.privateReply(e.id()).orElse(null);
        if (text==null || text.isBlank() || !verify(c,e.destination(),source(e))) {
            mapper.stopQueuedReply(e.id(),"CANCELLED");
            return;
        }
        String body=ChannelText.PLAIN_TEXT.render(text,20000);
        if (body.length()>16000) {
            mapper.stopQueuedReply(e.id(),"CANCELLED");
            return;
        }
        if (inbox.claimSend(c,e.id())) finish(e,submit(c,e.id(),e.destination(),body));
    }

    private static Map<String,String> source(Inbound e) {
        return Map.of("thread",e.threadId(),"id",e.messageId(),"sender",e.senderId(),"text",e.text());
    }

    private void instruction(Connection c,NoticeMapper.Notice n) {
        if (!"douyin".equals(n.application())) return;
        String text=null;
        if ("READY".equals(n.state())) {
            var composition=json.readTree(n.composition());
            if (!c.enabled() || !"TEXT".equals(composition.path("kind").asString("")) ||
                    composition.hasNonNull("replyTo") || !composition.path("mentions").isEmpty() ||
                    n.output()==null) {
                notices.cancel(n.id(),n.version());
                return;
            }
            var verification=verification(c,n.threadId(),null);
            if (!verification.path("ok").asBoolean(false)) {
                if (verification.path("restricted").asBoolean(false))
                    notices.invalid(n.id(),n.version(),"平台先前拒绝发送，本次连接已暂停自动发信");
                else notices.cancel(n.id(),n.version());
                return;
            }
            text="EXACT".equals(n.mode())?n.output():ChannelText.PLAIN_TEXT.render(n.output(),2000);
            var payload=json.writeValueAsString(Map.of("thread",n.threadId(),"text",text));
            if (!instructions.claim(c,n,payload)) return;
        }
        var r=submit(c,n.id(),n.threadId(),text);
        notices.receipt(n.id(),r);
    }

    private void report(Connection c, WorkNotice n) {
        String text=null;
        if ("QUEUED".equals(n.state())) {
            if (!c.enabled()) return;
            Map<String,String> origin=null;
            if (n.questionEvent()!=null) {
                var question=mapper.turn(n.id()).filter(e -> e.id().equals(n.questionEvent())
                        && e.connectionId().equals(c.id()) && "ASK".equals(e.decision()) && mapper.mayReply(e));
                if (question.isEmpty()) { mapper.cancelQueuedWorkNotice(n.id()); return; }
                origin=source(question.get());
            } else if (n.messageId()!=null) {
                origin=Map.of("id",n.messageId(),"thread",n.threadId(),"sender",n.senderId(),"text",n.original());
            }
            if (n.text()==null || n.text().length()>16000 || !verify(c,n.threadId(),origin)) {
                mapper.cancelQueuedWorkNotice(n.id());
                return;
            }
            text=ChannelText.PLAIN_TEXT.render(n.text(),16000);
            if (!inbox.claimWorkNotice(c,n.id())) return;
        }
        var r=submit(c,n.id(),n.threadId(),text);
        mapper.workNoticeState(n.id(),r.state(),r.sendId(),r.serverId());
    }

    private boolean verify(Connection c,String thread,Map<String,String> source) {
        return verification(c,thread,source).path("ok").asBoolean(false);
    }

    private JsonNode verification(Connection c,String thread,Map<String,String> source) {
        if (!child.authorised(c.ownerId())) return json.createObjectNode();
        var request=new HashMap<String,Object>();
        request.put("op","verify");
        request.put("account",c.accountId());
        request.put("identity",c.ownUsername());
        request.put("thread",thread);
        if (source!=null) request.put("source",source);
        return child.call(request);
    }

    // A null body can only look up the original operation, never submit it again.
    private DeliveryReceipt submit(Connection c,UUID operation,String thread,String text) {
        if (!child.authorised(c.ownerId())) return DeliveryReceipt.UNKNOWN;
        var request=new HashMap<String,Object>();
        request.put("op",text==null?"receipt":"send");
        request.put("operation",operation.toString());
        request.put("account",c.accountId());
        request.put("identity",c.ownUsername());
        request.put("thread",thread);
        request.put("revision",c.version());
        if (text!=null) request.put("text",text);
        try { return result(child.call(request),operation,c.accountId(),thread); }
        catch (RuntimeException interrupted) { return DeliveryReceipt.UNKNOWN; }
    }

    static DeliveryReceipt result(JsonNode response, UUID operation, String account, String thread) {
        if (!account.equals(response.path("account").asString("")) || !thread.equals(response.path("thread").asString(""))
                || !operation.toString().equals(response.path("operation").asString(""))) return DeliveryReceipt.UNKNOWN;
        String state=response.path("state").asString("");
        String send=response.path("send").asString("");
        String server=response.path("server").asString("");
        if (send.isBlank() || send.length()>128) return DeliveryReceipt.UNKNOWN;
        // Never persist the raw platform response, which can contain user data.
        var codes=JsonNodeFactory.instance.objectNode();
        for (String key : List.of("statusCode","checkCode")) {
            var code=response.path(key);
            if (code.isIntegralNumber() && code.canConvertToInt()) codes.put(key,code.intValue());
        }
        if ("FAILED".equals(state)) {
            if (response.path("restricted").asBoolean(false)) codes.put("detail","平台拒绝发送，本次连接已暂停自动发信");
            else if (response.path("contentRejected").asBoolean(false)) codes.put("detail","消息未通过平台内容检查");
        } else if (response.path("pendingReview").asBoolean(false)) {
            codes.put("detail","消息可能仍在审核中");
        }
        String evidence=codes.isEmpty() ? null : codes.toString();
        if ("FAILED".equals(state)) return new DeliveryReceipt("FAILED",send,null,evidence);
        if ("ACCEPTED".equals(state) && server.matches("[1-9][0-9]{0,39}") &&
                !response.path("pendingReview").asBoolean(false)) return new DeliveryReceipt("ACCEPTED",send,server,evidence);
        return new DeliveryReceipt("UNKNOWN",send,null,evidence);
    }
}
