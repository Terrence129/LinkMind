package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.ChannelText;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.UUID;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.ChannelMapper.Connection;
import static com.linkmind.channel.ChannelMapper.Inbound;
import static com.linkmind.channel.ChannelMapper.WorkNotice;
import static com.linkmind.channel.wechat.WechatMessage.field;

@Service
class WechatChannel {
    private static final ChannelText FORMAT = ChannelText.PLAIN_TEXT;
    private static final Logger log = LoggerFactory.getLogger(WechatChannel.class);
    private final ConversationSchema schema;
    private final WechatClient client;
    private final WechatDispatch dispatch;
    private final ChannelMapper mapper;
    private final NoticeMapper notices;
    private final NoticeService instructions;
    private final ChannelInbox inbox;
    private final LocalAccess access;
    private final ModelCatalog models;
    private final RuntimeSettings runtime;
    private final String owner;
    private final String accountSetting;
    private final AtomicBoolean receiving = new AtomicBoolean();
    private final AtomicBoolean sending = new AtomicBoolean();
    private volatile String receiveStatus = "CONNECTING";

    WechatChannel(WechatDispatch dispatch, WechatClient client, ChannelMapper mapper, ChannelInbox inbox, NoticeMapper notices, NoticeService instructions, LocalAccess access,
                  ModelCatalog models, RuntimeSettings runtime, ConversationSchema schema, @Value("${linkmind.wechat.owner}") String owner,
                  @Value("${linkmind.wechat.account}") String accountSetting) {
        this.client = client;
        this.dispatch=dispatch;
        this.schema = schema;
        this.mapper = mapper;
        this.notices = notices;
        this.instructions = instructions;
        this.inbox = inbox;
        this.access = access;
        this.models = models;
        this.runtime = runtime;
        this.owner = owner;
        this.accountSetting = accountSetting;
    }

    @org.springframework.context.annotation.Bean
    static ChannelTools.Features messagingFeatures() {
        return new ChannelTools.Features("wechat",
                Set.of("TEXT","QUOTE","MENTION","MENTION_ALL","FORWARD","COMBINE","RECALL","MARK_READ",
                        "IMAGE","FILE","VOICE","VIDEO","STICKER","CONTACT","SHARE"),
                Set.of("QUOTE","MENTION","QUOTE_AND_MENTION"),FORMAT);
    }

    boolean configuredFor(String user) {
        return client.configured() && owner.equals(user) && access.owners().contains(user);
    }

    String status(String user) {
        if (!configuredFor(user)) return "UNCONFIGURED";
        return mapper.connection(user).filter(Connection::enabled).isPresent() ? receiveStatus
                : ("CURSOR_EXPIRED".equals(receiveStatus) ? receiveStatus : "OFF");
    }

    public synchronized void enable(String user, Choice choice) {
        if (!configuredFor(user)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信连接未配置");
        if (choice.provider() == null || choice.model() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择支持工具调用的模型");
        }
        var route = models.settings(choice);
        if (route.protocol() == ModelCatalog.Protocol.COMPATIBLE_TEXT) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择支持工具调用的模型");
        }
        runtime.snapshot(user, choice, route);
        if (mapper.connection(user).filter(Connection::enabled).isPresent()) return;
        try {
            var selected = directoryAccount(user);
            long cursor = client.newest(selected.accountId());
            mapper.enable(new Connection(user, selected.accountId(), selected.ownUsername(),
                    true, 1, cursor, choice.provider(), choice.model(), "wechat", "微信"));
            receiveStatus = "CONNECTING";
        } catch (WechatClient.Unavailable failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法连接 Agent WeChat，请检查本机服务和 CLI 密钥");
        }
    }

    Connection directoryAccount(String user) {
        if (!configuredFor(user)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信连接未配置");
        var previous = mapper.connection(user);
        String requested = accountSetting.isBlank() ? previous.map(Connection::accountId).orElse("") : accountSetting;
        JsonNode selected = null;
        for (JsonNode item : client.accounts().path("items")) {
            if (!requested.isBlank() && !requested.equals(field(item, "id"))) continue;
            if (selected != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请用 LINKMIND_WECHAT_ACCOUNT 指定一个微信账号");
            }
            selected = item;
        }
        if (selected == null || !selected.path("authenticated").asBoolean(false)
                || field(selected, "ownUsername").isBlank() || field(selected, "id").isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先在 Agent WeChat 登录");
        }
        String account = field(selected, "id");
        String username = field(selected, "ownUsername");
        if (previous.filter(c -> !c.application().equals("wechat") || !account.equals(c.accountId()) || !username.equals(c.ownUsername())).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已保存的微信账号与当前登录账号不一致");
        }
        return previous.orElseGet(() -> new Connection(user, account, username, false, 1, 0, "", "", "wechat", "微信"));
    }

    public synchronized void disable(String user) {
        if (!owner.equals(user)) throw ChannelInbox.missing();
        inbox.disable(user, null);
        receiveStatus = "OFF";
    }

    @Scheduled(fixedRate = 1500)
    public void receive() {
        if (!configuredFor(owner) || !receiving.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                schema.ensureReady();
                mapper.connection(owner).filter(c -> "wechat".equals(c.application())).filter(Connection::enabled).ifPresent(this::stream);
            } catch (ResponseStatusException failure) {
                receiveStatus = "MODEL_UNAVAILABLE";
            } catch (RuntimeException failure) {
                log.debug("WeChat receiver temporarily unavailable ({})", failure.getClass().getSimpleName());
                receiveStatus = "DISCONNECTED";
            } finally {
                receiving.set(false);
            }
        });
    }

    private void stream(Connection connection) {
        try {
            if (!online(connection)) {
                receiveStatus = "DISCONNECTED";
                return;
            }
            client.stream(connection.accountId(), connection.cursor(), event -> {
                long cursor = Long.parseLong(field(event, "cursor"));
                var data = event.path("data");
                if ("message.recalled".equals(field(event,"kind")) || "message.updated".equals(field(event,"kind"))) {
                    inbox.changed(connection,cursor,field(data,"threadId"),field(data,"messageId"));
                    return;
                }
                WechatMessage message = null;
                if (WechatMessage.liveIncoming(event)) {
                    if (!online(connection)) throw new WechatClient.Unavailable(0);
                    message = verifiedMessage(connection, field(data, "threadId"), field(data, "messageId"));
                }
                inbox.receive(connection, cursor, message);
            }, () -> {
                if (mapper.connection(owner).filter(c -> c.enabled() && c.version() == connection.version()).isEmpty()) {
                    throw new StreamClosed();
                }
                receiveStatus = "LISTENING";
            });
            receiveStatus = "DISCONNECTED";
        } catch (StreamClosed closed) {
            // The Web switch or a new enable generation takes precedence over this stream.
        } catch (WechatClient.Unavailable failure) {
            if (failure.status == 410) {
                inbox.disable(owner, connection.version());
                receiveStatus = "CURSOR_EXPIRED";
            } else {
                receiveStatus = "DISCONNECTED";
            }
        }
    }

    @Scheduled(fixedRate = 2000)
    public void deliver() {
        if (!configuredFor(owner) || !schema.isReady() || !sending.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                mapper.connection(owner).filter(c -> "wechat".equals(c.application())).ifPresent(connection -> {
                    for (var item : mapper.unsettled(owner)) reconcile(connection, item);
                    if (connection.enabled()) {
                        for (var item : mapper.queued(owner)) dispatch(connection, item);
                    }
                    for (var task : notices.outbox(owner)) deliverInstruction(connection,task);
                    for (var notice : mapper.workNotices(owner)) deliverWorkNotice(connection, notice);
                });
            } catch (RuntimeException failure) {
                log.debug("WeChat delivery temporarily unavailable ({})", failure.getClass().getSimpleName());
            } finally {
                sending.set(false);
            }
        });
    }

    private void deliverInstruction(Connection connection, NoticeMapper.Notice task) {
        String account = connection.accountId();
        boolean ready="READY".equals(task.state());
        WechatDispatch.Request request=null;
        if (ready) {
            try {
                if (!connection.enabled()) {
                    notices.cancel(task.id(),task.version());
                    return;
                }
                if (!online(connection)) return;
                request=dispatch.prepare(account,task);
                if (!online(connection) || !instructions.claim(connection,task,request.body().toString())) return;
            } catch (IllegalArgumentException invalid) {
                notices.invalid(task.id(),task.version(),invalid.getMessage());
                return;
            } catch (WechatClient.Unavailable failure) {
                if (failure.status>=400 && failure.status<500 && failure.status!=429)
                    notices.invalid(task.id(),task.version(),"REFERENCE_UNAVAILABLE");
                return;
            }
        } else if (!connection.enabled()) return;

        // Only the winning READY claim can submit. An uncertain operation is reconciled by GET.
        try {
            if (!ready && !sameIdentity(connection,client.read(account,""))) return;
            var response=ready ? client.submit(account,request,task.id().toString()) : dispatch.poll(account,task);
            var result=dispatch.result(account,task,response);
            notices.receipt(task.id(),result.state(),result.sendId(),result.serverId(),result.evidence());
        } catch (WechatClient.Unavailable failure) {
            notices.receipt(task.id(),ready && Set.of(400,403,404,410,422).contains(failure.status) ? "FAILED" : "UNKNOWN",null,null,null);
        }
    }

    private void dispatch(Connection connection, Inbound item) {
        try {
            if (!online(connection)) return;
            WechatMessage current = verifiedMessage(connection, item.threadId(), item.messageId());
            if (current == null || !current.addressed() || !item.senderId().equals(current.sender())
                    || (item.ownerAddressed() && !current.verifiedSender())) {
                mapper.sendState(item.id(), "CANCELLED", null, null);
                return;
            }
            if (!current.text().equals(item.text())) {
                mapper.sendState(item.id(),"CANCELLED",null,null);
                return;
            }
            WechatDispatch.Request request;
            if (item.privateTurnId()!=null) {
                var text = mapper.privateReply(item.id());
                if (!current.verifiedSender() || !item.destination().equals(current.sender()) || text.isEmpty()) {
                    mapper.sendState(item.id(),"CANCELLED",null,null);
                    return;
                }
                request=dispatch.privateReply(item.destination(),text.get());
            } else {
                request=dispatch.reply(connection.accountId(),current,mapper.style(item.id()),item.decisionText());
            }
            if (online(connection)) submit(connection,item,request);
        } catch (IllegalArgumentException invalid) {
            mapper.sendState(item.id(),"CANCELLED",null,null);
        } catch (WechatClient.Unavailable failure) {
            // A failed eligibility check stays queued. A failed POST is already a claimed send.
        }
    }

    private synchronized void submit(Connection connection, Inbound item,WechatDispatch.Request request) {
        if (!inbox.claimSend(connection, item.id())) return;
        try {
            acceptReceipt(item, client.submit(connection.accountId(),request,item.id().toString()));
        } catch (WechatClient.Unavailable failure) {
            mapper.sendState(item.id(), "UNKNOWN", null, null);
        }
    }

    private void reconcile(Connection connection, Inbound item) {
        try {
            if (!sameIdentity(connection, client.read(connection.accountId(), ""))) return;
            acceptReceipt(item, client.read(connection.accountId(), "/sends/by-idempotency-key?key=" + item.id()));
        } catch (WechatClient.Unavailable failure) {
            mapper.sendState(item.id(), "UNKNOWN", null, null);
        }
    }

    private void acceptReceipt(Inbound item, JsonNode receipt) {
        var result = receiptFor(item.destination(), receipt);
        mapper.sendState(item.id(), result.state(), result.sendId(), result.serverId());
    }

    private void deliverWorkNotice(Connection connection, WorkNotice notice) {
        if ("QUEUED".equals(notice.state())) {
            if (!connection.enabled()) return;
            try {
                if (!online(connection)) return;
                if (notice.messageId()!=null) {
                    var current=verifiedMessage(connection,notice.threadId(),notice.messageId());
                    if (current==null || !current.addressed() || !current.verifiedSender()
                            || !current.sender().equals(notice.senderId()) || !current.text().equals(notice.original())) {
                        mapper.cancelQueuedWorkNotice(notice.id());
                        return;
                    }
                } else if (!WechatMessage.friend(notice.threadId(), client.read(connection.accountId(),
                        "/contacts/" + segment(notice.threadId())))) {
                    mapper.cancelQueuedWorkNotice(notice.id());
                    return;
                }
                submitWorkNotice(connection, notice);
            } catch (WechatClient.Unavailable failure) {
                if (failure.status == 404) mapper.cancelQueuedWorkNotice(notice.id());
            }
            return;
        }

        try {
            if (!sameIdentity(connection, client.read(connection.accountId(), ""))) return;
            var result = receiptFor(notice.threadId(),
                    client.read(connection.accountId(), "/sends/by-idempotency-key?key=" + notice.id()));
            mapper.workNoticeState(notice.id(), result.state(), result.sendId(), result.serverId());
        } catch (WechatClient.Unavailable failure) {
            mapper.workNoticeState(notice.id(), "UNKNOWN", null, null);
        }
    }

    private synchronized void submitWorkNotice(Connection connection, WorkNotice notice) {
        if (!inbox.claimWorkNotice(connection, notice.id())) return;
        try {
            var result = receiptFor(notice.threadId(),
                    client.send(connection.accountId(), notice.threadId(),
                            FORMAT.render(notice.text(),20000), notice.id().toString()));
            mapper.workNoticeState(notice.id(), result.state(), result.sendId(), result.serverId());
        } catch (WechatClient.Unavailable failure) {
            mapper.workNoticeState(notice.id(), "UNKNOWN", null, null);
        }
    }

    static SendReceipt receiptFor(String thread, JsonNode receipt) {
        if (!thread.equals(field(receipt, "destination")) || field(receipt, "id").isBlank()) {
            return new SendReceipt("UNKNOWN", null, null);
        }
        String serverId = field(receipt, "serverId");
        String state = switch (field(receipt, "state")) {
            case "accepted" -> serverId.isBlank() ? "UNKNOWN" : "ACCEPTED";
            case "queued", "submitting" -> "DISPATCHED";
            case "failed" -> "FAILED";
            case "cancelled" -> "CANCELLED";
            default -> "UNKNOWN";
        };
        return new SendReceipt(state, field(receipt, "id"), serverId.isBlank() ? null : serverId);
    }

    record SendReceipt(String state, String sendId, String serverId) {}

    private boolean online(Connection connection) {
        var status = client.read(connection.accountId(), "");
        return sameIdentity(connection, status) && status.path("authenticated").asBoolean(false)
                && "online".equals(field(status, "connection"));
    }

    private static boolean sameIdentity(Connection connection, JsonNode status) {
        return connection.accountId().equals(field(status, "id"))
                && connection.ownUsername().equals(field(status, "ownUsername"));
    }

    private WechatMessage verifiedMessage(Connection connection, String threadId, String messageId) {
        if (!WechatMessage.valid(threadId, 1024) || !WechatMessage.valid(messageId, 1024)) return null;
        String account = connection.accountId();
        try {
            var thread = client.read(account, "/threads/" + segment(threadId));
            var message = client.read(account, "/messages/" + segment(messageId));
            var verified = WechatMessage.eligible(connection.ownUsername(), threadId, messageId, thread, message, mapper.observing(connection.ownerId(),threadId));
            if (verified == null || (message.hasNonNull("accountId") && !account.equals(field(message,"accountId")))) return null;
            if ("direct".equals(verified.kind())) {
                var contact = client.read(account, "/contacts/" + segment(verified.sender()));
                return WechatMessage.friend(verified.sender(), contact) ? verified.withVerifiedSender() : null;
            }
            // Do not infer ownership from a display name, quoted author or typed mention.
            if (!verified.addressed() || mapper.ownerLink(connection.ownerId())
                    .filter(link -> link.identifies(verified.sender())).isEmpty()) return verified;
            if (!dispatch.memberPresent(account,threadId,verified.sender())) return verified;
            var contact = client.read(account, "/contacts/" + segment(verified.sender()));
            return WechatMessage.friend(verified.sender(),contact) ? verified.withVerifiedSender() : verified;
        } catch (WechatClient.Unavailable failure) {
            if (failure.status == 404) return null;
            throw failure;
        }
    }

    private static final class StreamClosed extends RuntimeException {}
}
