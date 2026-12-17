package com.linkmind.channel.telegram;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.*;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.model.ModelCatalog.Choice;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
record TelegramChannel(ChannelMapper channels,ChannelInbox inbox,ChannelReplies replies,TelegramApi api,
                       TelegramStore store,TelegramArchive archive,TelegramDelivery delivery,TransactionTemplate tx,
                       ConversationSchema schema,AccountAccess accounts,TelegramMedia media) implements ChannelEndpoint {
    @Bean
    static ChannelTools.Features telegramFeatures(com.linkmind.media.MediaWorker worker) {
        return new ChannelTools.Features("telegram",Set.of("TEXT"),Set.of("QUOTE","MENTION","QUOTE_AND_MENTION"),
                ChannelText.PLAIN_TEXT,()->null,"""
                Telegram 群内可直接向人或其他 Bot 说话。在正文中用独立的 @username 并用空格隔开，沿用用户给出的用户名。
                MENTION 只提醒当前发言人。其他人没有用户名时可沿用本条原生点名的 @显示名。不要编造账号或指令。
                @ 并不保证触发其他 Bot，本助手不会自动接续 Bot 消息。
                """,worker::available);
    }

    public String application() { return "telegram"; }
    public String label() { return "Telegram"; }
    public String accountIdType() { return "Telegram ID"; }
    public ManualText manualText() { return delivery; }
    public Reader reader() { return archive; }
    public boolean configuredFor(String owner) { return channels.application(owner,application()).isPresent(); }
    public String refresh(String owner) { return configuredFor(owner) ? "PARTIAL" : "UNCONFIGURED"; }
    public String status(String owner) {
        return channels.application(owner,application()).map(c->c.enabled()?store.status(c.id()):"OFF").orElse("UNCONFIGURED");
    }
    public boolean supports(ChannelMapper.Permissions grants,ChannelMapper.Access access) {
        return grants!=null && !grants.archiveRead()
                && (access==null || !Boolean.TRUE.equals(access.explore()));
    }
    public boolean currentQuestion(Connection c,ChannelMapper.Inbound event) {
        return delivery.source(c,event.threadId(),event.messageId(),event.senderId(),event.text());
    }

    public void enable(String owner,Choice choice,UUID connection,Long version) {
        var c=channels.application(owner,application()).filter(row->row.id().equals(connection) && version!=null
                && row.version()==version && !row.enabled()).orElseThrow(TelegramSession::changed);
        replies.validate(owner,application(),choice);
        if (channels.enable(new Connection(owner,c.accountId(),c.ownUsername(),true,c.version(),c.cursor(),
                choice.provider(),choice.model(),application(),label(),c.id()))!=1) throw TelegramSession.changed();
    }

    public void disable(String owner,UUID id,long version) {
        channels.application(owner,application()).filter(c->c.id().equals(id)).orElseThrow(ChannelInbox::missing);
        inbox.disable(owner,id,version);
    }

    private static final Set<UUID> polling=ConcurrentHashMap.newKeySet();
    private static final Set<UUID> sending=ConcurrentHashMap.newKeySet();

    @Scheduled(fixedDelay=1200)
    void tick() {
        if (!schema.isReady()) return;
        for (String owner:store.active()) {
            var c=channels.application(owner,application()).filter(Connection::enabled).orElse(null);
            if (c==null || !accounts.active(owner)) continue;
            start(polling,c,()->poll(c));
            start(sending,c,()->{ delivery.run(c); media.resolve(c); });
        }
    }

    private void start(Set<UUID> running,Connection c,Runnable work) {
        if (running.add(c.id())) Thread.startVirtualThread(()->{
            try { work.run(); }
            catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(TelegramChannel.class).warn("Telegram worker stopped: {}",failure.getClass().getSimpleName());
            } finally { running.remove(c.id()); }
        });
    }

    void poll(Connection c) {
        UUID lease=UUID.randomUUID();
        var cursor=store.acquire(c.id(),lease);
        if (cursor==null) return;
        String status="RECONNECTING";
        int delay=5;
        try {
            var updates=api.call(c,"getUpdates",Map.of("offset",cursor.position(),"timeout",12,"limit",25,
                    "allowed_updates",List.of("message","edited_message","my_chat_member")));
            if (!updates.isArray()) return;
            long next=cursor.position();
            for (var update:updates) {
                long uid=update.path("update_id").asLong(-1);
                if (uid<next) continue;
                if (!Boolean.TRUE.equals(tx.execute(t->accept(c,lease,cursor,update,uid)))) break;
                next=uid+1;
            }
            status="LISTENING";
            delay=0;
        } catch (TelegramApi.Failure failure) {
            status=switch (failure.code) {
                case 401,404 -> "LOGIN_REQUIRED";
                case 409 -> "CONFLICT";
                default -> "RECONNECTING";
            };
            delay=failure.code==409 || failure.code==401 ? Math.max(failure.delay,60) : failure.delay;
        } finally { store.release(c.id(),lease,status,delay); }
    }

    private boolean accept(Connection initial,UUID lease,TelegramStore.Cursor cursor,JsonNode update,long uid) {
        var c=channels.lockConnection(initial.ownerId(),initial.id()).orElse(null);
        if (c==null || !c.enabled() || initial.version()!=c.version() || !accounts.active(c.ownerId())
                || store.progress(c.id(),lease,uid+1)!=1) return false;
        long seq=c.cursor()+1;
        var membership=update.path("my_chat_member");
        if (Set.of("left","kicked").contains(membership.path("new_chat_member").path("status").asString(""))) {
            var threads=store.groupThreads(c.id(),membership.path("chat").path("id").asString(""));
            inbox.syncDirectory(c,List.of(),threads,OffsetDateTime.now());
        }
        var edit=update.path("edited_message");
        String route=TelegramMessage.thread(edit);
        if (route!=null && edit.path("message_id").asLong(0)>0) {
            long id=edit.path("message_id").asLong();
            store.invalidate(c.id(),route,id);
            var changed=new ArrayList<>(store.detachReplies(c.id(),route,Long.toString(id)));
            changed.add(Long.toString(id));
            inbox.changed(c,c.cursor(),seq,route,changed);
            return true;
        }
        var m=TelegramMessage.read(update.path("message"),c,channels);
        if (m!=null && (!m.occurredAt().isAfter(cursor.grantsFrom()) || m.occurredAt().isAfter(OffsetDateTime.now().plusSeconds(5)))) m=null;
        if (m!=null && !ChannelInbox.linkCode(m.text().strip())) {
            var peer=new ChannelInbox.Peer(m.thread(),m.kind(),m.title());
            inbox.syncDirectory(c,List.of(new ChannelInbox.DirectoryPage(m.kind(),List.of(peer),false)),Set.of(),OffsetDateTime.now());
            var row=media.row(c,m);
            if (store.add(c.id(),row)!=1) m=null;
        }
        inbox.receiveRecorded(c,c.cursor(),seq,m,media.recent().read(c,m),m==null?null:m.occurredAt());
        return true;
    }
}
