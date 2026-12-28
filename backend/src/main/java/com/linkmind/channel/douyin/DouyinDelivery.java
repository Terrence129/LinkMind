package com.linkmind.channel.douyin;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.OwnerContact;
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
record DouyinDelivery(DouyinAccounts accounts, OwnerContact contact, ChannelMapper mapper, ChannelInbox inbox, NoticeMapper notices,
                      NoticeService instructions, DouyinProcess child, ObjectMapper json, com.linkmind.media.MediaMapper media) implements com.linkmind.channel.ChannelEndpoint.ManualDelivery {
    public int limit() { return 16000; }
    public int fileLimit(Connection c) { return Boolean.TRUE.equals(accounts.background(c.id())) ? 0 : 6_000_000; }
    public DeliveryReceipt sendFile(Connection c,UUID operation,String thread,com.linkmind.media.MediaMapper.Artifact file,
                                    java.util.function.BooleanSupplier current) {
        return submit(c,operation,thread,"",file,current,null);
    }
    public String block() { return child.sendBlock(); }
    public boolean available(Connection c,String thread) { return verify(c,thread,null); }
    public DeliveryReceipt sendText(Connection c,UUID operation,String thread,String text,java.util.function.BooleanSupplier current) {
        return submit(c,operation,thread,text,null,current,null);
    }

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

    private void finish(Inbound e,DeliveryReceipt r) {
        String detail=r.evidence()==null ? null : json.readTree(r.evidence()).path("detail").asString(null);
        inbox.receipt(e.id(),r,detail);
    }

    private void reply(Connection c,Inbound e) {
        String text=e.privateTurnId()==null ? e.decisionText() : mapper.privateReply(e.id()).orElse(null);
        var sending=child.sending();
        if (sending.block()!=null) {
            // Only wait before dispatch. A later pass still checks the source, grant and outbox head.
            if (sending.loading() && e.decisionAt()!=null &&
                    e.decisionAt().plusSeconds(30).isAfter(java.time.OffsetDateTime.now())) return;
            accounts.blocked(e.id(),sending.loading() ? "发信会话列表加载超时，未提交" : sending.block());
            return;
        }
        var verified=verification(c,e.destination(),source(e));
        if (text==null || text.isBlank() || !verified.path("ok").asBoolean(false)) {
            mapper.stopQueuedReply(e.id(),"CANCELLED");
            return;
        }
        String body=format(verified).render(text,20000);
        if (body.length()>16000) {
            mapper.stopQueuedReply(e.id(),"CANCELLED");
            return;
        }
        if (inbox.claimSend(c,e.id())) finish(e,submit(c,e.id(),e.destination(),body,
                media.reply(e.id()).orElse(null),()->inbox.currentReply(c,e.id(),false),source(e)));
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
                    notices.invalid(n.id(),n.version(),verification.path("web").asBoolean(false)
                            ? "发信暂不可用，请检查抖音设置" : "平台先前拒绝发送，本次连接已暂停自动发信（10509）");
                else notices.cancel(n.id(),n.version());
                return;
            }
            text=n.text(format(verification));
            var payload=json.writeValueAsString(Map.of("thread",n.threadId(),"text",text));
            if (!instructions.claim(c,n,payload)) return;
            // Verify before handing text to the bridge, and again at its submit callback.
            if (!instructions.currentDispatch(c,n)) {
                instructions.receipt(n.id(),new DeliveryReceipt("CANCELLED",null,null,null));
                return;
            }
        }
        var r=text==null ? lookup(c,n.id(),n.threadId(),n.createdAt().toInstant().toEpochMilli())
                : submit(c,n.id(),n.threadId(),text,null,()->instructions.currentDispatch(c,n),null);
        instructions.receipt(n.id(),r);
    }

    private void report(Connection c, WorkNotice n) {
        String text=null;
        if ("QUEUED".equals(n.state())) {
            if (!c.enabled()) return;
            Map<String,String> origin=null;
            if (!contact.validSource(c,n)) {
                mapper.cancelQueuedWorkNotice(n.id());
                return;
            }
            if (n.messageId()!=null) {
                origin=Map.of("id",n.messageId(),"thread",n.threadId(),"sender",n.senderId(),"text",n.original());
            }
            var verified=verification(c,n.threadId(),origin);
            if (n.text()==null || n.text().length()>16000 || !verified.path("ok").asBoolean(false)) {
                mapper.cancelQueuedWorkNotice(n.id());
                return;
            }
            text=format(verified).render(n.text(),16000);
            if (!inbox.claimWorkNotice(c,n.id())) return;
        }
        var r=submit(c,n.id(),n.threadId(),text,null,()->inbox.currentReply(c,n.id(),true),null);
        mapper.workNoticeState(n.id(),r.state(),r.sendId(),r.serverId());
    }

    boolean currentQuestion(Connection c, Inbound event) {
        return verify(c,event.threadId(),source(event));
    }

    boolean verify(Connection c,String thread,Map<String,String> source) {
        return verification(c,thread,source).path("ok").asBoolean(false);
    }

    // The web editor folds empty paragraphs. Render once, before journaling and exact draft checks.
    private static ChannelText format(JsonNode verification) {
        return verification.path("web").asBoolean(false) ? ChannelText.COMPACT_PLAIN_TEXT : ChannelText.PLAIN_TEXT;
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

    private DeliveryReceipt lookup(Connection c,UUID operation,String thread,long since) {
        if (!child.authorised(c.ownerId())) return DeliveryReceipt.UNKNOWN;
        try {
            var response=child.call(Map.of("op","receipt","account",c.accountId(),"identity",c.ownUsername(),
                    "operation",operation.toString(),"thread",thread,"since",since));
            return result(response,operation,c.accountId(),thread);
        } catch (RuntimeException interrupted) { return DeliveryReceipt.UNKNOWN; }
    }

    // A null body can only look up the original operation, never submit it again.
    DeliveryReceipt submit(Connection c,UUID operation,String thread,String text) {
        return submit(c,operation,thread,text,null,()->false,null);
    }

    DeliveryReceipt submit(Connection c,UUID operation,String thread,String text,com.linkmind.media.MediaMapper.Artifact file,
                           java.util.function.BooleanSupplier current, Map<String,String> source) {
        if (text==null) return lookup(c,operation,thread,0);
        if (!child.authorised(c.ownerId())) return DeliveryReceipt.UNKNOWN;
        var request=new HashMap<String,Object>();
        request.put("op","send");
        request.put("operation",operation.toString());
        request.put("account",c.accountId());
        request.put("identity",c.ownUsername());
        request.put("thread",thread);
        request.put("revision",c.version());
        if (file!=null) request.put("artifact",file);
        else request.put("text",text);
        if (source!=null) request.put("source",source);
        request.put("background",Boolean.TRUE.equals(accounts.background(c.id())));
        try {
            return result(child.call(request,()->child.authorised(c.ownerId()) &&
                    mapper.application(c.ownerId(),"douyin").filter(a->a.enabled() && a.id().equals(c.id())
                            && a.version()==c.version()).isPresent() && current.getAsBoolean()),operation,c.accountId(),thread);
        }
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
            if (response.path("webBlocked").asBoolean(false)) codes.put("detail",switch(response.path("webIssue").asString("")) {
                case "PREPARE" -> "准备发送时中断，未提交，请检查草稿";
                case "COMPOSE" -> "输入后内容、焦点或会话发生变化，未提交，请检查草稿";
                case "DRAFT" -> "会话有草稿、引用或附件，请先处理";
                case "TARGET" -> "未找到可核实的目标会话，未提交";
                case "NOT_LISTED" -> "在已加载的抖音列表中未找到目标会话，未提交";
                case "AMBIGUOUS" -> "多个抖音列表项匹配目标会话，未提交";
                case "CLICK" -> "抖音列表项被遮挡或已变化，未能打开，未提交";
                case "NO_CHAT", "ROWS", "INBOX_FIELDS", "INBOX_IDENTITY" -> "已定位抖音列表项，未识别到可核实的聊天面板，未提交";
                case "WRONG_CHAT" -> "抖音当前会话编号与目标不符，未提交";
                case "SWITCH" -> "打开会话后未能核实目标编号，未提交";
                case "IDENTITY", "ACCOUNT", "CONFLICT" -> "无法核实当前抖音发信账号，未提交";
                case "FIELDS", "MULTIPLE" -> "抖音会话信息缺失或冲突，未提交";
                case "EDITOR" -> "未找到可用的输入框，未提交";
                case "AUTH" -> "授权、接管状态或原消息已变化，未提交";
                case "MEDIA" -> "后台发送仅支持文字";
                default -> "未能核实发信账号或目标，未提交，请检查抖音设置";
            });
            else if (response.path("restricted").asBoolean(false)) codes.put("detail","平台拒绝发送，本次连接已暂停自动发信");
            else if (response.path("contentRejected").asBoolean(false)) codes.put("detail","消息未通过平台内容检查");
        } else if (response.path("pendingReview").asBoolean(false)) {
            codes.put("detail","消息可能仍在审核中");
        }
        if ("UNKNOWN".equals(state) && response.path("matchingOutgoing").asBoolean(false)) {
            codes.put("matchingOutgoing",true);
            codes.put("detail","已查到本账号在该会话发出的同文消息，缺少原操作编号关联，不会重发");
        }
        String evidence=codes.isEmpty() ? null : codes.toString();
        if ("FAILED".equals(state)) {
            // AUTH is the bridge's explicit refusal before submission. Never infer it from a missing receipt.
            boolean cancelled=response.path("webBlocked").asBoolean(false) && "AUTH".equals(response.path("webIssue").asString(""));
            return new DeliveryReceipt(cancelled ? "CANCELLED" : "FAILED",send,null,evidence);
        }
        if ("ACCEPTED".equals(state) && server.matches("[1-9][0-9]{0,39}") &&
                !response.path("pendingReview").asBoolean(false)) return new DeliveryReceipt("ACCEPTED",send,server,evidence);
        return new DeliveryReceipt("UNKNOWN",send,null,evidence);
    }
}
