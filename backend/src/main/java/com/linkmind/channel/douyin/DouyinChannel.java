package com.linkmind.channel.douyin;

import com.linkmind.channel.*;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.model.ModelCatalog.Choice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
class DouyinChannel implements ChannelEndpoint, ChannelEndpoint.Reader {
    private static final Logger log=LoggerFactory.getLogger(DouyinChannel.class);
    private final ChannelMapper mapper;
    private final ChannelInbox inbox;
    private final ChannelReplies replies;
    private final DouyinProcess child;
    private final DouyinSession session;
    private final DouyinDelivery delivery;
    private final ConversationSchema schema;
    private final AtomicBoolean polling=new AtomicBoolean();
    private volatile Instant refreshAfter=Instant.MIN;
    private volatile String state="OFF";
    private volatile Map<String,Preview> previews=Map.of();

    DouyinChannel(ChannelMapper mapper, ChannelInbox inbox, ChannelReplies replies, DouyinProcess child,
                  DouyinSession session, DouyinDelivery delivery, ConversationSchema schema) {
        this.mapper=mapper;
        this.inbox=inbox;
        this.replies=replies;
        this.child=child;
        this.session=session;
        this.delivery=delivery;
        this.schema=schema;
    }

    @Bean
    static ChannelTools.Features douyinFeatures() {
        return new ChannelTools.Features("douyin",Set.of("TEXT"),Set.of(),ChannelText.PLAIN_TEXT);
    }

    public String application() { return "douyin"; }
    public String label() { return "抖音"; }
    public Reader reader() { return this; }
    public boolean supports(ChannelMapper.Permissions grants, ChannelMapper.Access access) {
        return grants!=null && !grants.archiveRead() && !grants.mediaRead() &&
                (access==null || !access.history() && !Boolean.TRUE.equals(access.ownerRequests())
                        && !Boolean.TRUE.equals(access.naturalReplies()));
    }
    public boolean configuredFor(String owner) {
        return child.authorised(owner) && child.installed() && mapper.application(owner,application()).filter(session::matches).isPresent();
    }
    public String status(String owner) {
        if (!configuredFor(owner)) return "UNCONFIGURED";
        if (mapper.application(owner,application()).filter(Connection::enabled).isEmpty()) return "OFF";
        return "ONLINE".equals(state)?"LISTENING":state;
    }
    public String refresh(String owner) { return configuredFor(owner) && "ONLINE".equals(state)?"PARTIAL":"UNAVAILABLE"; }

    public void enable(String owner, Choice choice, UUID connection, Long version) {
        if (!configuredFor(owner) || !"ONLINE".equals(session.inspect(owner).state())) throw ChannelInbox.inactive();
        replies.validate(owner,application(),choice);
        var c=mapper.application(owner,application()).filter(session::matches).orElseThrow(ChannelInbox::missing);
        if (!c.id().equals(connection) || version==null || c.version()!=version)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"连接已变化，请刷新后核对");
        if (!c.enabled() && mapper.enable(new Connection(owner,c.accountId(),c.ownUsername(),true,c.version(),c.cursor(),
                choice.provider(),choice.model(),application(),label(),c.id()))!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"账号状态已变化，请刷新后重试");
    }

    public void disable(String owner, UUID connection, long version) {
        if (!mapper.application(owner,application()).filter(session::matches).isPresent()) throw ChannelInbox.missing();
        inbox.disable(owner,connection,version);
    }

    @Scheduled(fixedDelay=1200)
    void poll() {
        if (!schema.isReady() || child.owner.isBlank() || !polling.compareAndSet(false,true)) return;
        Thread.startVirtualThread(() -> {
            try {
                if (!child.authorised(child.owner) || !child.installed()) {
                    child.stop();
                    previews=Map.of();
                    state="OFF";
                    return;
                }
                var bound=mapper.application(child.owner,application()).filter(session::matches);
                if (bound.filter(Connection::enabled).isPresent()) child.start(true);
                if (child.generation()==null) { state=bound.filter(Connection::enabled).isPresent()?"UNAVAILABLE":"OFF"; previews=Map.of(); return; }
                var status=session.inspect(child.owner);
                state=status.state();
                if (!"ONLINE".equals(state)) { previews=Map.of(); return; }
                var c=mapper.application(child.owner,application()).filter(session::matches).orElseThrow();
                if (Instant.now().isAfter(refreshAfter)) sync(c);
                if (c.enabled()) drain(c);
                else configure(c);
                mapper.application(child.owner,application()).filter(current->c.id().equals(current.id()) && current.version()==c.version())
                        .ifPresent(delivery::run);
            } catch (RuntimeException failure) {
                state="UNAVAILABLE";
                log.debug("Douyin sync unavailable ({})",failure.getClass().getSimpleName());
            } finally { polling.set(false); }
        });
    }

    private void configure(Connection c) {
        child.call(Map.of("op","configure","account",c.accountId(),"identity",c.ownUsername(),
                "cursor",c.cursor(),"revision",c.enabled()?c.version():0));
    }

    private void drain(Connection c) {
        for (int i=0;i<50;i++) {
            configure(c);
            var event=child.call(Map.of("op","next","account",c.accountId(),"identity",c.ownUsername(),
                    "cursor",c.cursor())).path("event");
            if (!event.isObject()) return;
            long seq=event.path("seq").asLong(0);
            if (seq!=c.cursor()+1) throw new IllegalStateException("抖音本地接收记录不连续");
            if ("change".equals(event.path("op").asString(""))) {
                inbox.changed(c,c.cursor(),seq,event.path("thread").asString(),event.path("id").asString(""),"");
            } else {
                // An event captured before a grant change may not inherit the new permissions.
                var message=event.path("revision").asLong(-1)==c.version() ? DouyinMessage.read(event,c) : null;
                if (message!=null && message.trigger()==ChannelMapper.Trigger.OBSERVE &&
                        !mapper.observing(c.ownerId(),c.id(),message.thread())) message=null;
                inbox.receive(c,c.cursor(),seq,message,null);
            }
            var now=mapper.application(c.ownerId(),application()).orElseThrow();
            if (!now.id().equals(c.id()) || !now.enabled() || now.cursor()!=seq) return;
            c=now;
        }
    }

    private void sync(Connection c) {
        var start=OffsetDateTime.now();
        var data=child.call(Map.of("op","directory","account",c.accountId(),"identity",c.ownUsername()));
        var pages=new ArrayList<ChannelInbox.DirectoryPage>();
        var next=new HashMap<String,Preview>();
        for (String kind:List.of("direct","group")) {
            var peers=new ArrayList<ChannelInbox.Peer>();
            for (var p:data.path("peers")) {
                String id=p.path("thread").asString("");
                String title=p.path("title").asString("");
                if (!kind.equals(p.path("kind").asString("")) || !id.matches("[0-9:_-]{1,128}") || title.isBlank()) continue;
                peers.add(new ChannelInbox.Peer(id,kind,title));
                var m=p.path("latest");
                if (m.isObject() && id.equals(m.path("thread").asString("")) && !ChannelInbox.linkCode(m.path("text").asString("").strip())) {
                    next.put(id,new Preview(m.path("text").asString(""),m.path("createdAt").asString(""),title,List.of()));
                }
            }
            pages.add(new ChannelInbox.DirectoryPage(kind,peers,false));
        }
        inbox.syncDirectory(c,pages,Set.of(),start);
        previews=Map.copyOf(next);
        refreshAfter=Instant.now().plusSeconds(8);
    }

    public Directory previews(Connection c, Set<String> threads) {
        if (!session.matches(c)) throw ChannelInbox.missing();
        return new Directory("抖音 · "+c.accountId(),previews,null);
    }

    public Page messages(Connection c,ChannelMapper.Thread thread,String cursor,String anchor) {
        if (!session.matches(c)) throw ChannelInbox.missing();
        var page=child.call(Map.of("op","messages","account",c.accountId(),"identity",c.ownUsername(),
                "thread",thread.threadId(),"before",Objects.toString(cursor,""),"anchor",Objects.toString(anchor,"")));
        var messages=new ArrayList<Message>();
        for (var row:page.path("messages")) {
            var message=display(thread,row);
            if (message!=null) messages.add(message);
        }
        return new Page(messages,page.path("nextCursor").asString(null),true,display(thread,page.path("anchor")));
    }

    private Message display(ChannelMapper.Thread thread, JsonNode m) {
        if (!m.isObject() || !thread.threadId().equals(m.path("thread").asString("")) ||
                !thread.kind().equals(m.path("kind").asString(""))) return null;
        String id=m.path("id").asString("");
        String text=m.path("text").asString("");
        if (id.isBlank() || ChannelInbox.linkCode(text.strip())) return null;
        return new Message(id,id,m.path("sender").asString(""),null,
                m.path("outgoing").asBoolean(false)?"outgoing":"incoming",
                m.path("createdAt").asString(""),text,null,false,Set.of(),null,DouyinMessage.share(m));
    }

    public Picture avatar(Connection account,String subject) { return null; }
    public Picture sticker(Connection account,ChannelMapper.Thread thread,String id) { return null; }
}
