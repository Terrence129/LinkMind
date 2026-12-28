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
    private final com.linkmind.media.MediaWorker worker;
    private final AtomicBoolean polling=new AtomicBoolean();
    private record Cache(UUID connection,Instant refreshAfter,String status,Directory directory,Map<String,String> contacts) {}
    private static final Directory NO_DIRECTORY = new Directory(new Face("", null), Map.of(), null);
    private static final Cache EMPTY=new Cache(null,Instant.MIN,"LOADING",NO_DIRECTORY,Map.of());
    private volatile Cache cache=EMPTY;
    private volatile String state="OFF";

    DouyinChannel(ChannelMapper mapper, ChannelInbox inbox, ChannelReplies replies, DouyinProcess child,
                  DouyinSession session, DouyinDelivery delivery, ConversationSchema schema, com.linkmind.media.MediaWorker worker) {
        this.worker=worker;
        this.mapper=mapper;
        this.inbox=inbox;
        this.replies=replies;
        this.child=child;
        this.session=session;
        this.delivery=delivery;
        this.schema=schema;
    }

    @Bean
    static ChannelTools.Features douyinFeatures(DouyinProcess child) {
        return new ChannelTools.Features("douyin",Set.of("TEXT"),Set.of(),ChannelText.PLAIN_TEXT,child::sendBlock);
    }

    public String application() { return "douyin"; }
    public String label() { return "抖音"; }
    @Override public String accountIdType() { return "UID"; }
    @Override public boolean listsGroupMembers() { return true; }
    public ManualDelivery manualDelivery() { return delivery; }
    public Reader reader() { return this; }
    public boolean supports(ChannelMapper.Permissions grants, ChannelMapper.Access access) {
        if (grants==null || grants.archiveRead()) return false;
        if (access==null) return true;
        boolean natural=Boolean.TRUE.equals(access.naturalReplies());
        if (!access.history() && !natural) return true;
        return mapper.ownedThread(child.owner,access.id())
                .filter(t->t.available() && t.connectionId().equals(grants.connection()))
                .filter(t->!natural || "group".equals(t.kind())).isPresent();
    }
    public boolean configuredFor(String owner) {
        return child.authorised(owner) && child.installed() && mapper.application(owner,application()).filter(session::matches).isPresent();
    }
    public String status(String owner) {
        if (!configuredFor(owner)) return "UNCONFIGURED";
        if (mapper.application(owner,application()).filter(Connection::enabled).isEmpty()) return "OFF";
        return "ONLINE".equals(state)?"LISTENING":state;
    }
    public boolean currentQuestion(Connection source,ChannelMapper.Inbound event) {
        return delivery.currentQuestion(source,event);
    }

    public String refresh(String owner) {
        if (!configuredFor(owner)) return "UNAVAILABLE";
        if (!"ONLINE".equals(state)) {
            return child.generation()!=null && Set.of("OFF","CONFIRM","AUTHENTICATING","STARTING").contains(state)
                    ? "LOADING" : "UNAVAILABLE";
        }
        var current=cache;
        return mapper.application(owner,application()).filter(c->c.id().equals(current.connection()))
                .map(c->current.status()).orElse("LOADING");
    }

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
                    cache=EMPTY;
                    state="OFF";
                    return;
                }
                synchronized (child) {
                    var active=mapper.application(child.owner,application()).filter(session::matches).filter(Connection::enabled);
                    active.ifPresent(c->child.start(c,true));
                    if (child.generation()==null) { state=active.isPresent()?"UNAVAILABLE":"OFF"; cache=EMPTY; return; }
                }
                var status=session.inspect(child.owner);
                state=status.state();
                if (!"ONLINE".equals(state)) { cache=EMPTY; return; }
                var c=mapper.application(child.owner,application()).filter(session::matches).orElseThrow();
                if (!c.id().equals(cache.connection()) || Instant.now().isAfter(cache.refreshAfter())) {
                    try { sync(c); }
                    catch (RuntimeException failure) {
                        // A directory failure must not interrupt event processing or send reconciliation.
                        log.warn("Douyin directory sync failed ({})",failure.getClass().getSimpleName());
                        cache=new Cache(c.id(),Instant.now().plusSeconds(8),"UNAVAILABLE",NO_DIRECTORY,Map.of());
                    }
                }
                synchronized (child) {
                    child.call(Map.of("op","restoreWeb","account",c.accountId(),"identity",c.ownUsername(),
                            "enabled",c.enabled() && Boolean.TRUE.equals(session.accounts().background(c.id()))));
                }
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
        var result=child.call(Map.of("op","configure","account",c.accountId(),"identity",c.ownUsername(),
                "cursor",c.cursor(),"revision",c.enabled()?c.version():0));
        if (c.enabled() && result.path("needsScope").asBoolean(false)) {
            var scope=session.accounts().checkpoints(c.ownerId(),c.id(),c.version());
            child.call(Map.of("op","recover","account",c.accountId(),"identity",c.ownUsername(),
                    "revision",c.version(),"scope",scope));
        }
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
                var message=event.path("revision").asLong(-1)==c.version() ? DouyinMessage.read(event,c,mapper) : null;
                if (message!=null && message.trigger()==ChannelMapper.Trigger.OBSERVE &&
                        !mapper.observing(c.ownerId(),c.id(),message.thread()) &&
                        !mapper.hasPrompt(c.ownerId(),c.id(),message.thread(),message.sender())) message=null;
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
        var incoming=new HashMap<String,Set<String>>();
        String status=data.path("status").asString("PARTIAL");
        if (!data.path("peers").isArray()) throw new IllegalStateException("抖音目录响应缺少会话列表");
        var contacts=new HashMap<String,String>();
        boolean counted=data.has("status") && !"UNAVAILABLE".equals(status);
        for (String kind:List.of("direct","group")) {
            var peers=new ArrayList<ChannelInbox.Peer>();
            boolean complete=data.path(kind).asBoolean(false);
            for (var p:data.path("peers")) {
                String id=p.path("thread").asString("");
                String title=p.path("title").asString("");
                if (!kind.equals(p.path("kind").asString(""))) continue;
                if (!id.matches("[0-9:_-]{1,128}") || title.isBlank()) {
                    complete=false;
                    status="PARTIAL";
                    continue;
                }
                String uid=p.path("uid").asString("");
                if ("direct".equals(kind) && uid.matches("[1-9][0-9]{0,39}")) contacts.put(id,uid);
                if (p.path("incoming").isArray()) {
                    var ids=new HashSet<String>();
                    for (var item:p.path("incoming")) {
                        String message=item.asString("");
                        if (!message.isBlank()) ids.add(message);
                    }
                    incoming.put(id,Set.copyOf(ids));
                } else counted=false;
                peers.add(new ChannelInbox.Peer(id,kind,title));
                var m=p.path("latest");
                var faces = new ArrayList<Face>();
                for (var member : p.path("faces")) faces.add(face(member));
                if (faces.isEmpty()) faces.add(new Face(title, null));
                String body = id.equals(m.path("thread").asString("")) ? m.path("text").asString("") : "";
                if (ChannelInbox.linkCode(body.strip())) body = "";
                String by = m.path("displayName").asString("");
                if ("group".equals(kind) && !by.isBlank() && !body.isBlank()) body = by + " · " + body;
                next.put(id,new Preview(body,m.path("createdAt").asString(""),title,faces));
            }
            pages.add(new ChannelInbox.DirectoryPage(kind,peers,complete));
        }
        inbox.syncDirectory(c,pages,Set.of(),start);
        cache=new Cache(c.id(),Instant.now().plusSeconds("LOADING".equals(status)?1:8),status,
                new Directory(face(data.path("self")), Map.copyOf(next),counted ? new Incoming(Map.copyOf(incoming),true) : null),Map.copyOf(contacts));
    }

    private static Face face(JsonNode node) {
        return new Face(node.path("name").asString(""),node.path("avatar").asString(null));
    }

    @Override public Map<String,String> memberLabels(Connection c,String room) {
        if (!session.matches(c)) throw ChannelInbox.missing();
        var members=child.call(Map.of("op","members","account",c.accountId(),"identity",c.ownUsername(),"thread",room)).path("members");
        if (!members.isArray() || !session.matches(c)) throw ChannelInbox.missing();
        var names=new HashMap<String,String>();
        for (var member:members) {
            String uid=member.path("uid").asString("");
            if (uid.matches("[1-9][0-9]{0,39}")) names.put(uid,member.path("name").asString(uid));
        }
        return names;
    }

    @Override public java.util.function.Function<String,String> contactIds(Connection c) {
        var current=cache;
        return c.id().equals(current.connection()) && session.matches(c) ? current.contacts()::get : thread -> null;
    }

    public Directory previews(Connection c, Set<String> threads) {
        if (!session.matches(c)) throw ChannelInbox.missing();
        var current=cache;
        return c.id().equals(current.connection()) ? current.directory() : NO_DIRECTORY;
    }

    public Page messages(Connection c,ChannelMapper.Thread thread,String cursor,String anchor) {
        return page(c,thread,cursor,anchor,false);
    }

    public Page history(Connection c,ChannelMapper.Thread thread,String cursor,String anchor) {
        return page(c,thread,cursor,anchor,c.enabled());
    }

    private Page page(Connection c,ChannelMapper.Thread thread,String cursor,String anchor,boolean platform) {
        if (!session.matches(c)) throw ChannelInbox.missing();
        var page=child.messages(c,thread.threadId(),cursor,anchor,platform,true);
        var messages=new ArrayList<Message>();
        for (var row:page.path("messages")) {
            var message=display(thread,row);
            if (message!=null) messages.add(message);
        }
        return new Page(messages,page.path("nextCursor").asString(null),true,display(thread,page.path("anchor")),
                page.path("source").asString("cache"));
    }

    private Message display(ChannelMapper.Thread thread, JsonNode m) {
        if (!m.isObject() || !thread.threadId().equals(m.path("thread").asString("")) ||
                !thread.kind().equals(m.path("kind").asString(""))) return null;
        String id=m.path("id").asString("");
        String text=m.path("text").asString("");
        if (id.isBlank() || ChannelInbox.linkCode(text.strip())) return null;
        var file=DouyinMessage.attachment(m);
        return new Message(id,id,m.path("displayName").asString(""),m.path("avatar").asString(null),
                m.path("outgoing").asBoolean(false)?"outgoing":"incoming",
                m.path("createdAt").asString(""),file!=null?"":text,null,false,
                file!=null || m.has("share") || m.path("incomplete").asBoolean(false) || text.isBlank() ? Set.of() : Set.of("copy"),
                file!=null?m.path("mediaRevision").asString(null):null,DouyinMessage.share(m),file!=null?List.of(file):List.of());
    }

    public Content attachment(Connection c,ChannelMapper.Thread thread,String message,String revision,int index,boolean preview) {
        if (index!=0 || !session.matches(c)) throw ChannelInbox.missing();
        var content=child.media(c,thread.threadId(),message,revision);
        if (preview) content=new Content(content.file(),worker.playable(content.bytes()));
        if (!session.matches(c)) throw ChannelInbox.missing();
        return content;
    }

    // Only SDK portrait URLs from the browser or an authorized directory lookup. Never follow redirects.
    public Picture avatar(Connection account,String subject) {
        if (!session.matches(account)) return null;
        return downloadPortrait(subject);
    }

    static Picture downloadPortrait(String subject) {
        var uri = java.net.URI.create(subject);
        String host = uri.getHost();
        if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo()!=null || uri.getPort()!=-1 || host==null
                || !(host.endsWith(".douyinpic.com") || host.endsWith(".byteimg.com"))) return null;
        try {
            var request = (javax.net.ssl.HttpsURLConnection) uri.toURL().openConnection();
            request.setInstanceFollowRedirects(false);
            request.setConnectTimeout(2500);
            request.setReadTimeout(3500);
            try {
                if (request.getResponseCode()!=200) return null;
                try (var body=request.getInputStream()) {
                    return Picture.read(request.getContentType(),body,1024*1024);
                }
            } finally { request.disconnect(); }
        } catch (java.io.IOException unavailable) {
            return null;
        }
    }
    public Picture sticker(Connection account,ChannelMapper.Thread thread,String id) { return null; }
}
