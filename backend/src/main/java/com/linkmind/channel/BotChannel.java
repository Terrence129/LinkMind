package com.linkmind.channel;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.model.ModelCatalog.Choice;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Shared lifecycle for bots with a private credential and an outbound long poll. */
public interface BotChannel extends ChannelEndpoint {
    ChannelMapper channels();
    ChannelInbox inbox();
    ChannelReplies replies();
    String pollStatus(UUID id);
    void poll(Connection account);
    void deliver(Connection account);

    default boolean configuredFor(String owner) { return channels().application(owner,application()).isPresent(); }
    default String status(String owner) {
        return channels().application(owner,application()).map(c->c.enabled()?pollStatus(c.id()):"OFF").orElse("UNCONFIGURED");
    }
    default void enable(String owner,Choice choice,UUID connection,Long version) {
        var c=channels().application(owner,application()).filter(row->row.id().equals(connection) && version!=null
                && row.version()==version && !row.enabled()).orElseThrow(this::changed);
        replies().validate(owner,application(),choice);
        if (channels().enable(new Connection(owner,c.accountId(),c.ownUsername(),true,c.version(),c.cursor(),
                choice.provider(),choice.model(),application(),label(),c.id()))!=1) throw changed();
    }
    default void disable(String owner,UUID id,long version) {
        channels().application(owner,application()).filter(c->c.id().equals(id)).orElseThrow(ChannelInbox::missing);
        inbox().disable(owner,id,version);
    }

    // Called inside the same transaction as saving or removing the provider credential.
    default Connection bind(String owner,String bot,String username) {
        UUID id=UUID.randomUUID();
        if (channels().bindBot(id,owner,bot,username,application(),label())!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"此账号已有绑定，请先核对连接");
        return channels().connection(owner,id).orElseThrow();
    }
    default void unbind(String owner,UUID id,long version) {
        var mapper=channels();
        var c=mapper.lockConnection(owner,id).filter(row->application().equals(row.application())
                && row.version()==version && !row.enabled()).orElseThrow(this::changed);
        mapper.lockOwnerConversations(owner);
        mapper.link(c.id(),null,null);
        mapper.clearOwnerRequests(c.id());
        mapper.cancelPending(c.id(),null);
        mapper.cancelWorkNotices(c.id());
        mapper.cancelBotNotices(c.id());
        if (mapper.unbindBot(c)!=1) throw changed();
    }
    private ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"请先停用并核对最新 "+label()+" 连接");
    }
}

@Component
final class BotPolling {
    private final Map<String,BotChannel> bots;
    private final ChannelMapper channels;
    private final ConversationSchema schema;
    private final AccountAccess accounts;
    private final Set<UUID> polling=ConcurrentHashMap.newKeySet(), sending=ConcurrentHashMap.newKeySet();

    BotPolling(List<BotChannel> bots,ChannelMapper channels,ConversationSchema schema,AccountAccess accounts) {
        this.bots=bots.stream().collect(java.util.stream.Collectors.toUnmodifiableMap(BotChannel::application,b->b));
        this.channels=channels;
        this.schema=schema;
        this.accounts=accounts;
    }

    @Scheduled(fixedDelay=1200)
    void tick() {
        if (!schema.isReady() || bots.isEmpty()) return;
        for (var c:channels.activeBots(bots.keySet())) {
            var bot=bots.get(c.application());
            if (!accounts.active(c.ownerId())) continue;
            start(polling,c,bot::poll);
            start(sending,c,bot::deliver);
        }
    }

    private void start(Set<UUID> running,Connection c,Consumer<Connection> work) {
        if (running.add(c.id())) Thread.startVirtualThread(()->{
            try { work.accept(c); }
            catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(BotPolling.class).warn("{} worker stopped: {}",c.application(),failure.getClass().getSimpleName());
            } finally { running.remove(c.id()); }
        });
    }
}
