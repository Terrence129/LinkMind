package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.OwnerContact;
import com.linkmind.channel.ChannelAudio;
import com.linkmind.channel.ChannelVoice;
import com.linkmind.channel.archive.RecentDiscussion;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.ChannelText;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.account.AccountAccess;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.channel.ChannelReplies;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.UUID;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.ChannelMapper.Connection;
import static com.linkmind.channel.ChannelMapper.Inbound;
import static com.linkmind.channel.ChannelMapper.Trigger;
import static com.linkmind.channel.ChannelMapper.WorkNotice;
import static com.linkmind.channel.wechat.WechatMessage.field;

@Service
class WechatChannel {
    private static final ChannelText FORMAT = ChannelText.PLAIN_TEXT;
    private static final Logger log = LoggerFactory.getLogger(WechatChannel.class);
    private final ConversationSchema schema;
    private final WechatClient client;
    private final WechatArchive archive;
    private final java.time.OffsetDateTime started=java.time.OffsetDateTime.now();
    private final WechatDispatch dispatch;
    private final ChannelMapper mapper;
    private final NoticeMapper notices;
    private final NoticeService instructions;
    private final ChannelInbox inbox;
    private final OwnerContact contact;
    private final ChannelAudio arrivals;
    private final WechatAudio audio;
    private final WechatVoiceDelivery voice;
    private final ChannelVoice delivery;
    private final AtomicBoolean reading = new AtomicBoolean();
    private final RecentDiscussion discussion;
    private final AccountAccess access;
    private final ChannelReplies replies;

    private final AtomicBoolean receiving = new AtomicBoolean();
    private final AtomicBoolean sending = new AtomicBoolean();
    private volatile String receiveStatus = "CONNECTING";

    WechatChannel(OwnerContact contact, WechatDispatch dispatch, WechatClient client, ChannelMapper mapper, ChannelInbox inbox, NoticeMapper notices, NoticeService instructions, AccountAccess access,
                  ChannelAudio arrivals, WechatAudio audio, WechatVoiceDelivery voice, ChannelReplies replies, RecentDiscussion discussion, ConversationSchema schema, WechatArchive archive) {
        this.archive=archive;
        this.client = client;
        this.dispatch=dispatch;
        this.schema = schema;
        this.mapper = mapper;
        this.notices = notices;
        this.instructions = instructions;
        this.inbox = inbox;
        this.contact = contact;
        this.arrivals = arrivals;
        this.audio = audio;
        this.voice = voice;
        this.delivery = voice.delivery();
        this.access = access;
        this.replies = replies;
        this.discussion = discussion;

    }

    @org.springframework.context.annotation.Bean
    static ChannelTools.Features messagingFeatures() {
        return new ChannelTools.Features("wechat",
                Set.of("TEXT","QUOTE","MENTION","MENTION_ALL","FORWARD","COMBINE","FAVORITE","RECALL","MARK_READ",
                        "IMAGE","FILE","VOICE","VIDEO","STICKER","CONTACT","SHARE"),
                Set.of("QUOTE","MENTION","QUOTE_AND_MENTION"),FORMAT,()->null,"",()->true);
    }

    boolean configuredFor(String user) {
        return client.configured() && client.owner().equals(user) && access.active(user);
    }

    String status(String user) {
        if (!configuredFor(user)) return "UNCONFIGURED";
        return mapper.application(user,"wechat").filter(Connection::enabled).isPresent() ? receiveStatus
                : ("CURSOR_EXPIRED".equals(receiveStatus) ? receiveStatus : "OFF");
    }

    public synchronized void enable(String user, Choice choice, UUID connection, Long version) {
        if (!configuredFor(user)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信连接未配置");
        replies.validate(user,"wechat",choice);
        if (mapper.application(user,"wechat").filter(Connection::enabled).isPresent()) return;
        try {
            var selected = directoryAccount(user);
            if (connection!=null && (!connection.equals(selected.id()) || version==null || selected.version()!=version))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"连接已变化，请刷新后核对");
            long cursor = client.newest(selected.accountId());
            if (mapper.enable(new Connection(user, selected.accountId(), selected.ownUsername(),
                    true, selected.version(), cursor, choice.provider(), choice.model(), "wechat", "微信", selected.id()))!=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"连接已变化，请刷新后核对");
            receiveStatus = "CONNECTING";
        } catch (WechatClient.Unavailable failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "请检查内置微信服务和登录状态");
        }
    }

    Connection directoryAccount(String user) {
        if (!configuredFor(user)) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信连接未配置");
        var previous = mapper.application(user,"wechat");
        String requested = client.account();
        JsonNode selected = null;
        for (JsonNode item : client.accounts().path("items")) {
            if (!requested.isBlank() && !requested.equals(field(item, "id"))) continue;
            if (selected != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "账号不唯一，请核对迁入的资料");
            }
            selected = item;
        }
        if (selected == null || !selected.path("authenticated").asBoolean(false)
                || field(selected, "ownUsername").isBlank() || field(selected, "id").isBlank()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请在 Channel 连接微信");
        }
        String account = field(selected, "id");
        String username = field(selected, "ownUsername");
        if (previous.filter(c -> !c.application().equals("wechat") || !account.equals(c.accountId()) || !username.equals(c.ownUsername())).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已保存的微信账号与当前登录账号不一致");
        }
        return previous.orElseGet(() -> new Connection(user, account, username, false, 1, 0, "", "", "wechat", "微信", UUID.randomUUID()));
    }

    public synchronized void disable(String user,UUID connection,long version) {
        if (!client.owner().equals(user)) throw ChannelInbox.missing();
        inbox.disable(user, connection, version);
        receiveStatus = "OFF";
    }

    @Scheduled(fixedRate = 1500)
    public void receive() {
        String owner=client.owner();
        if (!configuredFor(owner) || !receiving.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                schema.ensureReady();
                mapper.application(owner,"wechat").filter(c -> "wechat".equals(c.application())).filter(Connection::enabled).ifPresent(this::stream);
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

    // The media events carry no new authority. Resolve pending arrivals even when readiness was missed.
    @Scheduled(fixedDelay=1000)
    public void readPending() {
        String owner=client.owner();
        if (!configuredFor(owner) || !schema.isReady() || !reading.compareAndSet(false,true)) return;
        Thread.startVirtualThread(()->{
            try {
                var c=mapper.application(owner,"wechat").filter(bound->bound.enabled() && "wechat".equals(bound.application())).orElse(null);
                if (c==null) return;
                for (var arrival:arrivals.pending(owner,c.id())) {
                    if (arrivals.claim(arrival)==1) resolve(c,arrival);
                }
            } catch (RuntimeException failure) {
                log.debug("Media lookup unavailable ({})",failure.getClass().getSimpleName());
            } finally { reading.set(false); }
        });
    }

    private void resolve(Connection c,ChannelAudio.Arrival a) {
        String state="CANCELLED";
        try {
            if (!inbox.mayRead(c,a) || (a.spoken() && !audio.permitted(c))) return;
            if (!online(c)) throw new WechatClient.Unavailable(0);
            var message=verifiedMessage(c,a.thread(),a.message(),null);
            if (!ChannelInbox.matches(a,message)) return;
            String digest=null;
            if (a.spoken()) {
                var recording=audio.read(c.accountId(),a.message());
                if (recording==null) throw new WechatClient.Unavailable(0);
                if (!inbox.mayRead(c,a)) return;
                String text=audio.hear(c,recording);
                message=verifiedMessage(c,a.thread(),a.message(),null);
                if (!ChannelInbox.matches(a,message) || !online(c)) return;
                var latest=audio.read(c.accountId(),a.message());
                if (latest==null || !latest.digest().equals(recording.digest())) return;
                message=message.transcript(text);
                digest=recording.digest();
            }
            inbox.resume(c,a,message,digest,discussion.read(c,message));
        } catch (WechatClient.Unavailable e) {
            state=a.attempts()<9 ? "WAITING" : "UNAVAILABLE";
        } catch (ResponseStatusException | IllegalArgumentException e) {
            state="UNAVAILABLE";
        } catch (RuntimeException temporary) {
            state=a.attempts()<9 ? "WAITING" : "UNAVAILABLE";
            throw temporary;
        } finally {
            // A successful resume already attached its event atomically and no longer matches WAITING.
            arrivals.finish(a,state,null,null,null);
        }
    }

    private void stream(Connection connection) {
        try {
            if (!online(connection)) {
                receiveStatus = "DISCONNECTED";
                return;
            }
            String listening=mapper.historyGap(connection.id()) ? "LISTENING_WITH_GAP" : "LISTENING";
            client.stream(connection.accountId(), connection.cursor(), (previous,event) -> {
                long cursor = Long.parseLong(field(event, "cursor"));
                var data = event.path("data");
                if ("message.recalled".equals(field(event,"kind")) || ("message.updated".equals(field(event,"kind"))
                        && !"voice_note_finished".equals(field(data,"change")))) {
                    inbox.changed(connection,previous,cursor,field(data,"threadId"),field(data,"messageId"),field(data,"serverId"));
                    return;
                }
                java.time.OffsetDateTime recorded=null;
                try { recorded=java.time.OffsetDateTime.parse(field(event,"createdAt")); }
                catch (java.time.format.DateTimeParseException ignored) { /* After a handoff, a missing event time cannot authorise a reply. */ }
                boolean live=WechatMessage.liveIncoming(event);
                String thread=field(data,"threadId");
                boolean recovered=WechatMessage.incoming(event,"catchup") || (live && recorded!=null && recorded.isBefore(started)
                        && mapper.thread(connection.ownerId(),connection.id(),thread).map(t->"group".equals(t.kind())
                                || mapper.observing(connection.ownerId(),connection.id(),thread)).orElse(true));
                WechatMessage message=null;
                if (recovered ? mapper.observing(connection.ownerId(),connection.id(),thread) : live) {
                    if (!online(connection)) throw new WechatClient.Unavailable(0);
                    message=verifiedMessage(connection,thread,field(data,"messageId"),null);
                }
                if (recovered) {
                    inbox.recovered(connection,previous,cursor,message);
                    return;
                }
                inbox.receiveRecorded(connection,previous,cursor,message,
                        message!=null && message.spoken() ? null : discussion.read(connection,message),recorded);
            }, () -> {
                if (mapper.application(connection.ownerId(),"wechat").filter(c -> c.enabled() && c.id().equals(connection.id()) && c.version() == connection.version()).isEmpty()) {
                    throw new StreamClosed();
                }
                receiveStatus = listening;
            });
            receiveStatus = "DISCONNECTED";
        } catch (StreamClosed closed) {
            // The Web switch or a new enable generation takes precedence over this stream.
        } catch (WechatClient.Unavailable failure) {
            if (failure.status == 410) {
                receiveStatus = "RECOVERING";
                mapper.application(connection.ownerId(),"wechat")
                        .filter(c->c.enabled() && c.id().equals(connection.id()) && c.version()==connection.version())
                        .ifPresent(this::recoverHistory);
            } else {
                receiveStatus = "DISCONNECTED";
            }
        }
    }

    // Pin a new stream boundary before scanning. Replays use message IDs, never the live reply path.
    private void recoverHistory(Connection c) {
        if (!online(c)) return;
        long head=client.newest(c.accountId());
        if (head<c.cursor()) {
            receiveStatus="CURSOR_EXPIRED";
            return;
        }
        for (var scope:mapper.historyScopes(c)) {
            var seen=new java.util.HashSet<String>();
            String cursor="";
            while (seen.add(cursor) && seen.size()<=100) {
                if (!mapper.historyScopes(c).contains(scope) || !online(c)) return;
                String thread=scope.thread();
                var rows=new java.util.ArrayList<WechatMessage>();
                var recalled=new java.util.ArrayList<String>();
                JsonNode page;
                try {
                    page=client.read(c.accountId(),"/threads/"+segment(thread)+"/messages?limit=50"
                            +(cursor.isEmpty()?"":"&cursor="+segment(cursor)));
                } catch (WechatClient.Unavailable failure) {
                    if (failure.status==403 || failure.status==404 || failure.status==410) break;
                    throw failure;
                }
                if (!page.path("items").isArray()) break;
                boolean before=true;
                for (var message:page.path("items")) {
                    if (!thread.equals(field(message,"threadId")) || message.hasNonNull("accountId")
                            && !c.accountId().equals(field(message,"accountId"))) continue;
                    var at=WechatMessage.occurredAt(message);
                    if (at!=null && at.isBefore(scope.since())) continue;
                    before=false;
                    String id=field(message,"id");
                    if (!WechatMessage.valid(id,1024)) continue;
                    if (message.path("recall").isObject()) recalled.add(id);
                    else if (at!=null && "incoming".equals(field(message,"direction"))) {
                        var verified=verifiedMessage(c,thread,id,null);
                        if (verified!=null) rows.add(verified);
                    }
                }
                inbox.historyPage(c,head,thread,rows,recalled);
                cursor=field(page,"nextCursor");
                if (before || cursor.isBlank()) break;
            }
        }
        // Even a complete history listing cannot recover every expired event, e.g. deletions.
        if (mapper.resumeHistory(c,head)==1) receiveStatus="CONNECTING";
    }

    @Scheduled(fixedRate = 2000)
    public void deliver() {
        String owner=client.owner();
        if (!configuredFor(owner) || !schema.isReady() || !sending.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                mapper.application(owner,"wechat").filter(c -> "wechat".equals(c.application())).ifPresent(this::deliverBatch);
            } catch (RuntimeException failure) {
                log.debug("WeChat delivery temporarily unavailable ({})", failure.getClass().getSimpleName());
            } finally {
                sending.set(false);
            }
        });
    }

    private void deliverBatch(Connection connection) {
        // Only one waiting operation per address competes for a poll slot.
        try (var batch=Executors.newVirtualThreadPerTaskExecutor()) {
            for (var item : mapper.unsettled(connection)) batch.execute(() -> {
                if (mapper.checkReply(item.id(),item.sendState())==1) reconcile(connection,item);
            });
            if (connection.enabled()) {
                for (var item : mapper.queued(connection)) batch.execute(() -> {
                    if (mapper.checkReply(item.id(),item.sendState())==1) dispatch(connection,item);
                });
            }
            for (var task : notices.outbox(connection.ownerId(),connection.id())) batch.execute(() -> {
                if (notices.check(task.id(),task.version())==1) deliverInstruction(connection,task);
            });
            for (var notice : mapper.workNotices(connection)) batch.execute(() -> {
                if (mapper.checkWorkNotice(notice.id(),notice.state())==1) deliverWorkNotice(connection,notice);
            });
        }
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
            if (ready && request.body().has("artifactId")) {
                try {
                    dispatch.attach(account,task,request);
                    if (!online(connection)) throw new IllegalArgumentException();
                } catch (IllegalArgumentException | WechatClient.Unavailable failure) {
                    instructions.receipt(task.id(),new DeliveryReceipt("FAILED",null,null,null));
                    return;
                }
            }
            if (ready && !instructions.currentDispatch(connection,task)) {
                instructions.receipt(task.id(),new DeliveryReceipt("CANCELLED",null,null,null));
                return;
            }
            var response=ready ? client.submit(account,request,task.id().toString()) : dispatch.poll(account,task);
            var result=dispatch.result(account,task,response);
            instructions.receipt(task.id(),result);
        } catch (WechatClient.Unavailable failure) {
            instructions.receipt(task.id(),new DeliveryReceipt(
                    ready && Set.of(400,403,404,410,422).contains(failure.status) ? "FAILED" : "UNKNOWN",
                    null,null,JsonNodeFactory.instance.objectNode().put("httpStatus",failure.status).toString()));
        }
    }

    private WechatMessage recheck(Connection connection, Inbound item) {
        var current = verifiedMessage(connection, item.threadId(), item.messageId(),
                item.trigger()==Trigger.FOLLOW_UP ? item.referenceServerId() : null);
        if (current == null || (!current.addressed() && !item.ownerAddressed()) || !item.senderId().equals(current.sender())
                || !audio.matches(connection,current,item.text()) || (item.ownerAddressed() && !current.verifiedSender())) return null;
        if (item.trigger()==null) {
            return current.trigger()==Trigger.DIRECT || current.trigger()==Trigger.MENTION ? current : null;
        }
        String digest=current.quote()==null ? null : com.linkmind.Sha256.hex(current.quote());
        if (!java.util.Objects.equals(item.quoteDigest(),digest)) return null;
        if ("OWNER".equals(item.decision()) && !current.verifiedSender()) return null;
        return item.trigger()==current.trigger() && java.util.Objects.equals(item.referenceServerId(),current.referenceServerId())
                ? current : null;
    }

    private void dispatch(Connection connection, Inbound item) {
        try {
            if (!online(connection)) return;
            WechatMessage current = recheck(connection, item);
            if (current == null) {
                mapper.stopQueuedReply(item.id(),"CANCELLED");
                return;
            }
            WechatDispatch.Request request;
            if (item.privateTurnId()!=null) {
                var text = mapper.privateReply(item.id());
                if (!current.verifiedSender() || !item.destination().equals(current.sender()) || text.isEmpty()) {
                    mapper.stopQueuedReply(item.id(),"CANCELLED");
                    return;
                }
                request=dispatch.privateReply(item.destination(),text.get());
            } else {
                request=dispatch.reply(connection.accountId(),current,mapper.style(item.id()),item.decisionText());
            }
            var artifact=dispatch.media().reply(item.id());
            if (artifact.isPresent()) {
                voice.startArtifact(connection,delivery.reply(item,false),request,artifact.get(),
                        ()->online(connection) && recheck(connection,item)!=null);
                return;
            }
            if (delivery.start(connection,delivery.reply(item,current.spoken()),request.body().path("text").asString(),
                        !request.body().has("mentions") && !request.body().has("quote"),
                        ()->online(connection) && recheck(connection,item)!=null,voice)) return;
            if (online(connection)) submit(connection,item,request);
        } catch (IllegalArgumentException invalid) {
            mapper.stopQueuedReply(item.id(),"CANCELLED");
        } catch (WechatClient.Unavailable failure) {
            // A failed eligibility check stays queued. A failed POST is already a claimed send.
        }
    }

    private void submit(Connection connection, Inbound item,WechatDispatch.Request request) {
        if (inbox.claimSend(connection,item.id())) post(connection,item,request);
    }

    private void post(Connection connection, Inbound item,WechatDispatch.Request request) {
        try {
            acceptReceipt(connection,item, client.submit(connection.accountId(),request,item.id().toString()));
        } catch (WechatClient.Unavailable failure) {
            mapper.sendState(item.id(), "UNKNOWN", null, null);
        }
    }

    private void reconcile(Connection connection, Inbound item) {
        try {
            if (!sameIdentity(connection, client.read(connection.accountId(), ""))) return;
            if (delivery.resume(connection,delivery.reply(item,arrivals.source(connection.ownerId(),connection.id(),item.threadId(),item.messageId()).isPresent()),
                    ()->online(connection) && recheck(connection,item)!=null,voice)) return;
            acceptReceipt(connection,item, client.read(connection.accountId(), "/sends/by-idempotency-key?key=" + item.id()));
        } catch (WechatClient.Unavailable failure) {
            mapper.sendState(item.id(), "UNKNOWN", null, null);
        }
    }

    private void acceptReceipt(Connection connection, Inbound item, JsonNode receipt) {
        var result = receiptFor(connection.accountId(),item.destination(),item.sendId(),receipt);
        inbox.receipt(item.id(),result);
    }

    boolean currentQuestion(Connection connection,Inbound event) {
        return online(connection) && recheck(connection,event)!=null;
    }

    private boolean validWorkSource(Connection connection,WorkNotice notice) {
        if (notice.text()==null || !contact.validSource(connection,notice)) return false;
        if (notice.messageId()!=null) {
            var origin=mapper.message(connection.ownerId(),connection.id(),notice.threadId(),notice.messageId()).orElse(null);
            if (origin==null) return false;
            var current=recheck(connection,origin);
            if (current==null || (current.trigger()!=Trigger.MENTION && current.trigger()!=Trigger.QUOTE
                    && current.trigger()!=Trigger.FOLLOW_UP) || !current.verifiedSender()
                    || !current.sender().equals(notice.senderId()) || !audio.matches(connection,current,notice.original())) {
                return false;
            }
        } else if (!WechatMessage.friend(notice.threadId(), client.read(connection.accountId(),
                "/contacts/" + segment(notice.threadId())))) {
            return false;
        }
        return true;
    }

    private void deliverWorkNotice(Connection connection, WorkNotice notice) {
        if ("QUEUED".equals(notice.state())) {
            if (!connection.enabled()) return;
            try {
                if (!online(connection)) return;
                if (!validWorkSource(connection,notice)) {
                    mapper.cancelQueuedWorkNotice(notice.id());
                    return;
                }
                if (notice.questionEvent()==null && notice.questionRoute()==null && delivery.start(connection,ChannelVoice.work(notice),FORMAT.render(notice.text(),20000),true,
                        ()->online(connection) && validWorkSource(connection,notice),voice)) return;
                submitWorkNotice(connection, notice);
            } catch (WechatClient.Unavailable failure) {
                if (failure.status == 404) mapper.cancelQueuedWorkNotice(notice.id());
            }
            return;
        }

        try {
            if (!sameIdentity(connection, client.read(connection.accountId(), ""))) return;
            if (delivery.resume(connection,ChannelVoice.work(notice),()->online(connection) && validWorkSource(connection,notice),voice)) return;
            var result = receiptFor(connection.accountId(),notice.threadId(),notice.sendId(),
                    client.read(connection.accountId(), "/sends/by-idempotency-key?key=" + notice.id()));
            mapper.workNoticeState(notice.id(), result.state(), result.sendId(), result.serverId());
        } catch (WechatClient.Unavailable failure) {
            mapper.workNoticeState(notice.id(), "UNKNOWN", null, null);
        }
    }

    private void submitWorkNotice(Connection connection, WorkNotice notice) {
        var text=FORMAT.render(notice.text(),20000);
        if (!inbox.claimWorkNotice(connection, notice.id())) return;
        // A revoked claim is cancellable only here, before the winning sender invokes the client.
        if (!inbox.currentReply(connection,notice.id(),true)) {
            mapper.workNoticeState(notice.id(),"CANCELLED",null,null);
            return;
        }
        try {
            var result = receiptFor(connection.accountId(),notice.threadId(),notice.sendId(),
                    client.send(connection.accountId(),notice.threadId(),text,notice.id().toString()));
            mapper.workNoticeState(notice.id(), result.state(), result.sendId(), result.serverId());
        } catch (WechatClient.Unavailable failure) {
            mapper.workNoticeState(notice.id(), "UNKNOWN", null, null);
        }
    }

    static DeliveryReceipt receiptFor(String account, String thread, String knownId, JsonNode receipt) {
        String id=field(receipt,"id");
        boolean media=receipt.hasNonNull("threadId");
        if (!thread.equals(field(receipt,media ? "threadId" : "destination")) || id.isBlank()
                || (receipt.hasNonNull("destination") && !thread.equals(field(receipt,"destination")))
                || !account.equals(field(receipt,"accountId"))
                || (knownId!=null && !knownId.equals(id))) {
            return new DeliveryReceipt("UNKNOWN", knownId, null, null);
        }
        String serverId = field(receipt, media ? "serverMessageId" : "serverId");
        String state = switch (field(receipt, "state")) {
            case "accepted" -> serverId.isBlank() ? "UNKNOWN" : "ACCEPTED";
            case "queued", "submitting" -> "DISPATCHED";
            case "running" -> media ? "DISPATCHED" : "UNKNOWN";
            case "failed" -> "FAILED";
            case "cancelled" -> "CANCELLED";
            default -> "UNKNOWN";
        };
        return new DeliveryReceipt(state, id, serverId.isBlank() ? null : serverId, null);
    }

    private boolean online(Connection connection) {
        var status = client.read(connection.accountId(), "");
        return sameIdentity(connection, status) && status.path("authenticated").asBoolean(false)
                && "online".equals(field(status, "connection"));
    }

    private static boolean sameIdentity(Connection connection, JsonNode status) {
        return connection.accountId().equals(field(status, "id"))
                && connection.ownUsername().equals(field(status, "ownUsername"));
    }

    private WechatMessage verifiedMessage(Connection connection, String threadId, String messageId, String followUpTo) {
        if (!WechatMessage.valid(threadId, 1024) || !WechatMessage.valid(messageId, 1024)) return null;
        String account = connection.accountId();
        try {
            var thread = client.read(account, "/threads/" + segment(threadId));
            var message = client.read(account, "/messages/" + segment(messageId));
            if (message.hasNonNull("accountId") && !account.equals(field(message,"accountId"))) return null;
            String paired="group".equals(field(thread,"kind")) ? mapper.ownerLink(connection.ownerId(),connection.id())
                    .map(ChannelMapper.OwnerLink::subjectId).orElse(null) : null;
            boolean pairedGroup=paired!=null && paired.equals(field(message,"senderId"));
            boolean review=pairedGroup && (mapper.hasPrompt(connection.ownerId(),connection.id(),threadId,field(message,"senderId"))
                    || mapper.reviewEvent(connection.id(),threadId,messageId));
            var verified = WechatMessage.eligible(connection.ownUsername(), threadId, messageId, thread, message,
                    review || mapper.observing(connection.ownerId(),connection.id(),threadId),
                    server -> mapper.sentToGroup(connection.ownerId(),connection.id(),threadId,server),
                    () -> mapper.continuation(connection.ownerId(),connection.id(),threadId,followUpTo));
            if (verified == null) return null;
            if ("direct".equals(verified.kind())) {
                var contact = client.read(account, "/contacts/" + segment(verified.sender()));
                return WechatMessage.friend(verified.sender(), contact) ? verified.withVerifiedSender(WechatArchive.name(contact,"nickname")) : null;
            }
            // The room nickname is a label, never proof of ownership or a cross-account match.
            if ((verified.senderName().isEmpty() || verified.mentionsOthers()) && mapper.permissions(connection.ownerId(),connection.id())
                    .filter(ChannelMapper.Permissions::recordMemory).isPresent())
                verified=verified.withRoster(archive.memberNames(connection,threadId,true),message.path("mentions"),
                        connection.ownUsername(),paired);
            if (!pairedGroup) return verified;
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
