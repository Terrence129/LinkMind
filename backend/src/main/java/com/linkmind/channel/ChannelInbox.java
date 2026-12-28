package com.linkmind.channel;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.archive.ArchiveMapper;
import com.linkmind.channel.archive.RecentDiscussion;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.social.CollaborationSources;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import static com.linkmind.channel.ChannelMapper.*;

@Service
public class ChannelInbox {
    /** The adapter verifies platform identity, direction, membership and addressing before admission. */
    public interface Incoming {
        String thread();
        String kind();
        String title();
        String id();
        String sender();
        default String senderName() { return sender(); }
        default Map<String,String> mentionedMembers() { return Map.of(); }
        /** Stable within this connection. Omit when the adapter cannot verify cross-thread identity. */
        default boolean verifiedSender() { return false; }
        String text();
        default boolean image() { return false; }
        default boolean attachment() { return false; }
        default boolean spoken() { return false; }
        default ChannelEndpoint.Share share() { return null; }
        default String serverId() { return ""; }
        String quote();
        OffsetDateTime occurredAt();
        Trigger trigger();
        default boolean addressed() { return trigger()!=Trigger.OBSERVE; }
        default String referenceServerId() { return null; }
        default boolean mentionsOthers() { return false; }
    }
    public record Peer(String id, String kind, String title) {}
    public record DirectoryPage(String kind,List<Peer> peers,boolean complete) {}

    private static final String LINK_PREFIX = "LinkMind-";
    private final ChannelMapper mapper;
    private final SessionService sessions;
    private final ChannelTurns channels;
    private final NoticeMapper notices;
    private final NoticeService instructions;
    private final ObjectMapper json;
    private final CollaborationSources sources;
    private final ChannelReplies replies;
    private final MemoryService memory;
    private final ArchiveMapper archive;
    private final ChannelAudio audio;
    private final com.linkmind.voice.VoiceService voices;
    private final AccountAccess accounts;
    private final OriginMapper origins;

    ChannelInbox(ChannelMapper mapper, SessionService sessions, ChannelTurns channels, ObjectMapper json, NoticeMapper notices, NoticeService instructions,
                CollaborationSources sources, MemoryService memory, ArchiveMapper archive, ChannelAudio audio,
                com.linkmind.voice.VoiceService voices, AccountAccess accounts, ChannelReplies replies, OriginMapper origins) {
        this.origins=origins;
        this.replies=replies;
        this.accounts=accounts;
        this.audio=audio;
        this.voices=voices;
        this.mapper = mapper;
        this.sessions = sessions;
        this.channels = channels;
        this.json = json;
        this.notices = notices;
        this.instructions = instructions;
        this.sources = sources;
        this.memory = memory;
        this.archive=archive;
    }

    @Transactional
    public void changed(Connection observed,long previous,long cursor,String thread,String id,String serverId) {
        changed(observed,previous,cursor,thread,id.isBlank() ? List.of(serverId)
                : serverId.isBlank() || id.equals(serverId) ? List.of(id) : List.of(id,serverId));
    }

    @Transactional
    public void changed(Connection observed,long previous,long cursor,String thread,List<String> ids) {
        var current=advance(observed,previous,cursor);
        if (current!=null) for (String id:ids) invalidate(current,cursor,thread,id);
    }

    // The adapter proves the predecessor, including any provider-specific gaps.
    // Progress and the event (or its durable media reservation) commit together.
    private Connection advance(Connection observed,long previous,long cursor) {
        var current=mapper.lockConnection(observed.ownerId(),observed.id()).orElseThrow();
        if (!sameBinding(current,observed) || !current.enabled() || current.version()!=observed.version()
                || cursor<=current.cursor()) return null;
        if (previous!=current.cursor() || mapper.advance(current,cursor)!=1)
            throw new IllegalStateException("Channel stream must resume at its committed cursor");
        return current;
    }

    private void invalidate(Connection current,long cursor,String thread,String id) {
        audio.invalidate(current.id(),thread,id);
        archive.changed(current.id(),thread,id,cursor);
        archive.invalidate(current.id(),thread,id);
        mapper.cancelChanged(current.id(),thread,id);
        if (mapper.withdrawObservation(current.id(),thread,id)>0) sources.accessChanged(current.ownerId());
    }

    @Transactional
    public void receive(Connection observed, long previous, long cursor, Incoming message, RecentDiscussion.Window recent) {
        receiveRecorded(observed,previous,cursor,message,recent,null);
    }

    @Transactional
    public void receiveRecorded(Connection observed,long previous,long cursor,Incoming message,RecentDiscussion.Window recent,OffsetDateTime recorded) {
        var current=advance(observed,previous,cursor);
        if (current!=null) accept(current,cursor,message,recent,null,null,recorded);
    }

    /** Historical messages may supply evidence but never pair, answer, approve, or start work. */
    @Transactional
    public void recovered(Connection observed,long previous,long cursor,Incoming message) {
        recoverMessage(advance(observed,previous,cursor),message);
    }

    @Transactional
    public void historyPage(Connection observed,long head,String thread,List<? extends Incoming> messages,List<String> recalled) {
        var current=mapper.lockConnection(observed.ownerId(),observed.id()).orElseThrow();
        if (!sameBinding(current,observed) || current.version()!=observed.version() || current.cursor()!=observed.cursor()
                || mapper.historyScopes(current).stream().noneMatch(s->s.thread().equals(thread)))
            throw new IllegalStateException("History permission changed");
        for (String id:recalled) invalidate(current,head,thread,id);
        for (var message:messages) if (thread.equals(message.thread())) recoverMessage(current,message);
    }

    private void recoverMessage(Connection current,Incoming message) {
        if (current==null || message==null || message.spoken()) return;
        origins.lock(current.ownerId());
        if (!notices.admit(current.ownerId(),message.occurredAt())) return;
        boolean owner=message.verifiedSender() && mapper.ownerLink(current.ownerId(),current.id())
                .filter(l->l.identifies(message.sender())).isPresent();
        if ("group".equals(message.kind()) || (message.verifiedSender() && !owner)) observe(current,message,true,owner);
    }

    @Transactional
    public void resume(Connection observed, ChannelAudio.Arrival arrival, Incoming message, String digest, RecentDiscussion.Window recent) {
        var current=mapper.lockConnection(observed.ownerId(),observed.id()).orElseThrow();
        if (sameBinding(current,observed) && current.enabled() && current.version()==observed.version())
            accept(current,arrival.cursor(),message,recent,arrival,digest,arrival.recordedAt());
    }

    private void accept(Connection current,long cursor,Incoming message,RecentDiscussion.Window recent,
                        ChannelAudio.Arrival arrival,String digest,OffsetDateTime recorded) {
        if (message == null) return;
        var link = mapper.ownerLink(current.ownerId(),current.id()).orElse(null);
        if (message.share()==null && !message.spoken() && linkCode(message.text().strip())) {
            if (link != null && message.text().strip().equals(link.challenge())
                    && "direct".equals(message.kind()) && message.thread().equals(link.challengeThreadId())
                    && message.verifiedSender() && !message.sender().isBlank()
                    && link.expiresAt().isAfter(OffsetDateTime.now())) {
                pair(current, message.thread(), message.sender());
            }
            return;
        }
        // Progress still commits on pause. A replay must never revive an old instruction.
        origins.lock(current.ownerId());
        var sent=recorded!=null ? recorded : message.occurredAt();
        if (!notices.admit(current.ownerId(),sent)) return;
        if (!mapper.received(current,message.thread(),message.id())) {
            var selected = ensureThread(current, new Peer(
                    message.thread(), message.kind(), message.title()));
            if (selected.kind().equals(message.kind())) {
                mapper.observeThread(current.id(), message.thread());
                var content = json.createObjectNode().put("threadId",message.thread()).put("senderId", message.sender()).put("text", message.text());
                boolean ownQuote = message.referenceServerId()!=null && message.trigger()!=Trigger.FOLLOW_UP;
                if (message.quote() != null && !ownQuote) content.put("quote", message.quote());
                if ("group".equals(selected.kind())) {
                    content.put("trigger", message.trigger().name());
                    if (message.occurredAt()!=null) content.put("sentAt", message.occurredAt().toString());
                    if (message.mentionsOthers()) content.put("mentionsOthers",true);
                    if (ownQuote) content.put("quotesAssistant",true);
                }
                UUID id = UUID.randomUUID();
                boolean owner = link != null && message.verifiedSender() && link.identifies(message.sender());
                boolean privateEntry = owner && "direct".equals(selected.kind()) && selected.threadId().equals(link.threadId());
                boolean groupOwner=owner && "group".equals(selected.kind());
                boolean candidate=(privateEntry || groupOwner) && message.share()==null && !message.mentionsOthers()
                        && (message.quote()==null || ownQuote);
                var prompts=candidate && sent!=null && mapper.hasPrompt(current.ownerId(),current.id(),message.thread(),message.sender())
                        ? mapper.prompts(current.ownerId(),current.id(),message.thread(),
                        message.sender(),message.referenceServerId(),sent) : List.<Prompt>of();
                boolean reviewOnly=groupOwner && message.trigger()!=Trigger.MENTION && !prompts.isEmpty();
                boolean ownerAddressed=groupOwner && (message.trigger()==Trigger.MENTION || reviewOnly
                        || (message.trigger()==Trigger.QUOTE && ownQuote && !message.mentionsOthers()));
                var grants = mapper.permissions(current.ownerId(),current.id()).orElseThrow();
                boolean following = message.trigger()==Trigger.FOLLOW_UP;
                boolean addressed = reviewOnly || message.addressed() && (!following || mapper.continuation(current.ownerId(),current.id(),message.thread(),null)
                        .filter(s -> s.equals(message.referenceServerId())).isPresent());
                boolean group="group".equals(selected.kind());
                var scope=group || (!owner && message.verifiedSender()) ? mapper.access(current.ownerId(),selected.conversationId()).orElseThrow() : null;
                boolean learn=scope!=null && (!group || grants.recordMemory()) && Boolean.TRUE.equals(scope.observeMemory());
                var watches=audience(selected,privateEntry,message.trigger(),scope);
                var responders = watches.stream().filter(w -> w.replyScope()!=null).toList();
                // A single reply authority per event. Never merge distinct scopes.
                Watch reply = responders.size()==1 ? responders.getFirst() : null;
                Watch primary = reply!=null ? reply : watches.isEmpty() ? null : watches.getFirst();
                boolean allowed=mapper.control(selected.conversationId()).map(x->{
                    var boundary=x.expiresAt()==null?x.effectiveAt():x.expiresAt();
                    var now=OffsetDateTime.now();
                    return recorded!=null && !boundary.isAfter(now) && !recorded.isBefore(boundary) && !recorded.isAfter(now.plusSeconds(1));
                }).orElse(true);
                boolean mayRespond = allowed && (privateEntry || (addressed &&
                        (watches.isEmpty() ? grants.receiveReplies() : reply!=null)));
                if (!mayRespond && watches.isEmpty() && !learn) {
                    return;
                }
                if (arrival==null && (message.spoken() || audio.waiting(grants.connection(),message.thread()))) {
                    if (!message.spoken() || (grants.mediaRead() && voices.enabled(current.ownerId()))) {
                        audio.register(new ChannelAudio.Arrival(grants.connection(),message.thread(),message.id(),message.sender(),
                                message.serverId(),current.version(),cursor,message.trigger().name(),audience(watches),
                                message.spoken(),0,recorded));
                    }
                    return;
                }
                if (arrival!=null && (!arrival.connection().equals(grants.connection()) || current.version()!=arrival.version()
                        || !audience(watches).equals(arrival.watches()) || !matches(arrival,message)
                        || (message.spoken() && (!grants.mediaRead() || !voices.enabled(current.ownerId()))))) {
                    audio.finish(arrival,"CANCELLED",null,null,null);
                    return;
                }
                if (!mayRespond && watches.isEmpty()) {
                    observe(current,message,true,groupOwner);
                    if (arrival!=null && audio.finish(arrival,"DONE",digest,message.spoken()?message.text():null,null)!=1)
                        throw new IllegalStateException("Media arrival was invalidated");
                    return;
                }
                if (message.image()) content.put("medium","IMAGE");
                if (message.attachment()) content.put("medium","ATTACHMENT");
                if (message.spoken()) content.put("medium","VOICE");
                content.put("messageId",message.id());
                if (message.share()!=null) {
                    content.put("application",current.application()).put("medium","SHARE");
                    content.putObject("share").put("id",message.share().id())
                            .put("title",message.share().title()).put("author",message.share().author());
                }
                var receipt = mayRespond ? channels.queueChannel(current.ownerId(),current.id(),
                        privateEntry ? sessions.main(current.ownerId()).id() : selected.conversationId(),
                        privateEntry && message.share()==null ? message.text() : json.writeValueAsString(content),id,privateEntry) : null;
                mapper.admit(new Inbound(id,current.ownerId(),message.thread(),message.id(),message.sender(),
                        receipt==null ? null : receipt.turnId(),current.version(),message.text(),null,null,null,
                        null,null,null,null,privateEntry,primary==null ? null : primary.workId(),primary==null ? null : primary.id(),ownerAddressed,null,null,
                        message.trigger(),message.referenceServerId(),null,current.id(),groupOwner),reviewOnly,
                        receipt!=null && message.image() && grants.mediaRead() ? cursor : null,
                        receipt!=null && message.attachment() && grants.mediaRead() ? cursor : null);
                if (arrival!=null && audio.finish(arrival,"DONE",digest,message.spoken()?message.text():null,id)!=1)
                    throw new IllegalStateException("Media arrival was invalidated");
                if (ownQuote && message.quote()!=null) content.put("quote",message.quote());
                if (!watches.isEmpty()) {
                    if (message.verifiedSender()) mapper.verifySender(id);
                    if (message.occurredAt()!=null) content.put("sentAt",message.occurredAt().toString());
                    if (recorded!=null) content.put("recordedAt",recorded.toString());
                    // Persist the fan-out with the inbound cursor. Revalidate each work under its own lock below.
                    for (int start=0; start<watches.size(); start+=256)
                        mapper.deliver(id,watches.subList(start,Math.min(start+256,watches.size())));
                }
                boolean accepted = watches.isEmpty();
                String event = watches.isEmpty() ? null : json.writeValueAsString(content.put("application",current.application())
                        .put("conversation",selected.title()).put("conversationKind",selected.kind()).put("replyHandledInChannel",mayRespond)
                        .put("eventId",id.toString()).put("target",selected.conversationId().toString())
                        .put("verifiedSender",message.verifiedSender()));
                for (var watch : watches) {
                    boolean watching=watch.accountId().equals(current.accountId()) && channels.receiveWatchedChannel(
                            current.ownerId(),watch,id,event);
                    if (watch==reply && watching) accepted=true;
                }
                if (!mayRespond || !accepted) {
                    mapper.decide(id,"OBSERVE",null);
                    if (receipt!=null) channels.observeChannelTurn(receipt.turnId());
                }
                boolean ownerRequest = accepted && ownerAddressed && receipt != null && mapper.ownerRequestAllowed(receipt.turnId());
                if (accepted && receipt != null) {
                    String background = null;
                    if (recent != null && recent.resource().equals(selected.conversationId())
                            && (recent.ownerOnly() ? ownerRequest && grants.archiveRead()
                                : group && scope.history())) {
                        String items = json.writeValueAsString(recent.lines());
                        if (!archive.changedSince(grants.connection(), cursor, items)) background = items;
                    }
                    String quote = message.quote();
                    if (background != null || quote != null) mapper.saveBackground(id, quote, background);
                }
                if (ownerRequest) {
                    // Record the group input once. Only the bound owner turn runs a model.
                    var turn=channels.startOwnerRequest(current.ownerId(),current.id(),receipt.turnId(),id,message.text());
                    channels.observeChannelTurn(receipt.turnId());
                    prompts.forEach(prompt->mapper.bindReview(prompt,turn));
                } else if (privateEntry && receipt!=null) {
                    prompts.forEach(prompt->mapper.bindReview(prompt,receipt.turnId()));
                }
                boolean received=group && grants.recordMemory() && receipt!=null && accepted && message.addressed();
                if (learn || received) observe(current,message,!received,groupOwner);
                if (!privateEntry && receipt!=null) instructions.refresh(current,selected.conversationId());
            }
        }
    }

    private static String audience(List<Watch> watches) {
        return com.linkmind.conversation.session.Session.digest(watches.stream().map(Watch::toString).sorted().toList().toString());
    }

    private List<Watch> audience(ChannelMapper.Thread thread,boolean paired,Trigger trigger,Access scope) {
        if (paired || (trigger==Trigger.OBSERVE && (scope==null || !scope.observeAll()))) return List.of();
        return mapper.watches(thread.conversationId());
    }

    public static boolean matches(ChannelAudio.Arrival a,Incoming m) {
        return m!=null && a.thread().equals(m.thread()) && a.message().equals(m.id()) && a.sender().equals(m.sender())
                && a.server().equals(m.serverId()) && a.trigger().equals(m.trigger().name()) && a.spoken()==m.spoken();
    }

    public boolean mayRead(Connection c,ChannelAudio.Arrival a) {
        if (c.version()!=a.version() || !c.enabled() || !origins.enabled(c.ownerId())) return false;
        var grants=mapper.permissions(c.ownerId(),c.id()).filter(p->p.version()==a.version() && p.connection().equals(a.connection())).orElse(null);
        var thread=mapper.thread(c.ownerId(),c.id(),a.thread()).filter(ChannelMapper.Thread::available).orElse(null);
        if (grants==null || thread==null) return false;
        boolean paired="direct".equals(thread.kind()) && mapper.ownerLink(c.ownerId(),c.id())
                .filter(l->l.identifies(a.sender()) && a.thread().equals(l.threadId())).isPresent();
        var scope=paired ? null : mapper.access(c.ownerId(),thread.conversationId()).orElseThrow();
        var watches=audience(thread,paired,Trigger.valueOf(a.trigger()),scope);
        return audience(watches).equals(a.watches()) && (paired || !watches.isEmpty()
                || (scope!=null && ("direct".equals(thread.kind()) || grants.recordMemory()) && Boolean.TRUE.equals(scope.observeMemory()))
                || (grants.receiveReplies() && !"OBSERVE".equals(a.trigger())));
    }

    private static boolean sameBinding(Connection current,Connection observed) {
        return current.id().equals(observed.id()) && current.ownerId().equals(observed.ownerId())
                && current.application().equals(observed.application()) && current.accountId().equals(observed.accountId())
                && current.ownUsername().equals(observed.ownUsername());
    }

    @Transactional
    public void syncDirectory(Connection observed,List<DirectoryPage> pages,java.util.Set<String> departed,OffsetDateTime started) {
        mapper.bindDirectory(observed);
        var saved = mapper.lockConnection(observed.ownerId(),observed.id()).orElseThrow(ChannelInbox::missing);
        if (!sameBinding(saved,observed) || saved.version()!=observed.version()) return;
        for (var page:pages) {
            if (page.peers().stream().anyMatch(peer -> !page.kind().equals(peer.kind()))) throw new IllegalArgumentException();
            String peers = json.writeValueAsString(page.peers());
            if (!page.peers().isEmpty()) mapper.present(saved,page.kind(),peers);
            if (page.complete()) mapper.hideMissing(saved.id(),page.kind(),peers,started);
        }
        if (!departed.isEmpty()) mapper.hideDepartedGroups(saved.id(),json.writeValueAsString(departed),started);
        mapper.cancelUnavailable(saved.id());
    }

    private ChannelMapper.Thread ensureThread(Connection c, Peer peer) {
        return mapper.thread(c.ownerId(),c.id(), peer.id()).orElseGet(() -> {
            var thread = new ChannelMapper.Thread(c.ownerId(), peer.id(), UUID.randomUUID(), peer.title(),
                    peer.kind(), "", null, true, null, 0, c.id());
            mapper.createConversation(thread);
            mapper.createThread(thread);
            return thread;
        });
    }

    private void observe(Connection c,Incoming message,boolean ordinary,boolean owner) {
        if (message.text()==null || linkCode(message.text().strip())
                || message.occurredAt()==null || message.sender().length()>256 || message.id().length()>512) return;
        String name=message.senderName();
        if (name==null || name.isBlank() || name.length()>256 || name.indexOf(0)>=0) name=message.sender();
        String body=message.share()==null ? message.text() :
                json.writeValueAsString(Map.of("sharedCard",message.share()));
        var event=new CollaborationSources.Event(message.id(),message.sender(),name,message.occurredAt(),body,null);
        mapper.registerObservation(c,message.thread(),message.id(),message.serverId(),event.occurredAt(),ordinary).ifPresent(feed->{
            var input=replies.observation(c.ownerId(),c.id());
            input.putAll(Map.of("owner",owner,"assistant",false,"ordinary",ordinary,
                    "server",message.serverId(),"name",event.name(),"mentions",message.mentionedMembers()));
            sources.observe(c.ownerId(),feed,event,json.writeValueAsString(input));
        });
    }

    @Transactional
    public void receipt(UUID id,DeliveryReceipt result) { receipt(id,result,null); }

    @Transactional
    public void receipt(UUID id,DeliveryReceipt result,String detail) {
        if (mapper.recordSend(id,result.state(),result.sendId(),result.serverId(),detail)!=1 || !"ACCEPTED".equals(result.state())) return;
        mapper.acceptedSpeech(id).filter(s->s.speaker().length()<=256 && !s.text().isBlank()
                && notices.currentSpeech(s.owner(),id)).ifPresent(s->
            sources.observe(s.owner(),s.feed(),new CollaborationSources.Event(
                    "reply/"+id,s.speaker(),"LinkMind",s.at(),s.text(),null),s.input()));
    }

    public static boolean linkCode(String text) {
        if (!text.startsWith(LINK_PREFIX) || text.length() != LINK_PREFIX.length() + 36) return false;
        try {
            String uuid = text.substring(LINK_PREFIX.length());
            return UUID.fromString(uuid).toString().equals(uuid);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Transactional
    public Challenge beginLink(String owner, UUID id) {
        var current=mapper.lockThread(owner,id);
        if (!current.enabled()) throw inactive();
        var thread = mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        if (!"direct".equals(thread.kind())) throw ChannelInbox.missing();
        var expires = OffsetDateTime.now().plusMinutes(5);
        String code = LINK_PREFIX + UUID.randomUUID();
        mapper.challenge(current, thread.threadId(), code, expires);
        return new Challenge(code, expires);
    }

    @Transactional
    public void unlink(String owner, UUID id) {
        var current=mapper.lockThread(owner,id);
        var thread = mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        var link = mapper.ownerLink(owner,current.id()).orElseThrow(ChannelInbox::missing);
        if (Objects.equals(link.threadId(),thread.threadId())) pair(current,null,null);
    }

    private void pair(Connection current,String thread,String subject) {
        mapper.lockOwnerConversations(current.ownerId());
        mapper.link(current.id(),thread,subject);
        if (mapper.endObservation(current.id(),thread)>0) sources.accessChanged(current.ownerId());
        mapper.clearOwnerRequests(current.id());
        changeAccess(current);
    }

    private void changeAccess(Connection current) {
        if (mapper.changeAccess(current)!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"连接权限已变化，请核对最新设置");
        cancelPending(current.id());
    }

    private void cancelPending(UUID connection) {
        mapper.cancelPending(connection,null);
        mapper.cancelWorkNotices(connection);
    }

    @Transactional
    public void permissions(String owner, ChannelMapper.Permissions change, ChannelMapper.Access resource) {
        if (change==null) throw missing();
        var connection=mapper.lockConnection(owner,change.connection()).orElseThrow(ChannelInbox::missing);
        boolean withdrew=(!change.recordMemory() && mapper.permissions(owner,change.connection()).orElseThrow().recordMemory())
                || (resource!=null && Boolean.FALSE.equals(resource.observeMemory())
                    && mapper.access(owner,resource.id()).map(Access::observeMemory).orElse(false));
        if (change.version()!=connection.version() || mapper.permissionsChange(owner,change)!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"连接权限已变化，请核对最新设置");
        if (resource!=null && mapper.accessChange(owner,connection.id(),resource)!=1)
            throw missing();
        if (resource!=null && Boolean.FALSE.equals(resource.explore()))
            withdrew |= mapper.withdrawExploration(owner,json.writeValueAsString(List.of(resource.id())))>0;
        if (withdrew) sources.accessChanged(owner);
        cancelPending(connection.id());
    }

    /** A null field leaves that setting untouched on every selected conversation. */
    public record Batch(UUID connection, long version, List<UUID> threads, Boolean history, Boolean naturalReplies,
                        Boolean ownerRequests, Boolean observeAll, Boolean observeMemory, Boolean explore,
                        String guidance, Map<UUID, Long> revisions) {}

    @Transactional
    public void batch(String owner, Batch change) {
        var connection=mapper.lockConnection(owner,change.connection()).orElseThrow(ChannelInbox::missing);
        var grants = mapper.permissions(owner,connection.id()).filter(p -> p.connection().equals(change.connection())
                && p.version() == change.version()).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "连接权限已变化，请核对最新设置"));
        boolean groupsOnly = change.naturalReplies()!=null || change.ownerRequests()!=null || change.observeAll()!=null;
        boolean accessChange=groupsOnly || change.history()!=null || change.observeMemory()!=null || change.explore()!=null;
        if (change.threads() == null || change.threads().isEmpty()
                || (!accessChange && change.guidance() == null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择会话和要修改的设置");
        }
        if (change.guidance() != null && (change.guidance().length() > 4000 || change.guidance().indexOf(0) >= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "回复范围最多 4000 字");
        }
        var linked = mapper.ownerLink(owner,connection.id()).filter(link -> link.subjectId() != null).map(OwnerLink::threadId).orElse(null);
        if (Boolean.TRUE.equals(change.ownerRequests()) && linked == null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先完成本人配对");
        if (Boolean.TRUE.equals(change.naturalReplies()) && !grants.receiveReplies())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请先开启「接待新消息」");

        var ids = json.writeValueAsString(change.threads());
        var threads = mapper.selectedThreads(owner,connection.id(),ids);
        if (threads.size() != change.threads().size() || threads.stream().anyMatch(t ->
                t.threadId().equals(linked) || groupsOnly && !"group".equals(t.kind())
                || change.explore()!=null && !"direct".equals(t.kind())
                || change.observeMemory()!=null && !threads.getFirst().kind().equals(t.kind()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "所选会话已变化或不支持此设置，请重新选择");
        }
        if (change.guidance() != null) {
            String guidance = change.guidance().strip();
            for (var thread : threads) updateScope(thread, guidance,
                    change.revisions()==null ? null : change.revisions().get(thread.conversationId()));
        }
        if (accessChange && mapper.batchAccess(owner,connection.id(),ids,change)>0) {
            boolean withdrew=Boolean.FALSE.equals(change.explore()) && mapper.withdrawExploration(owner,ids)>0;
            if (withdrew || Boolean.FALSE.equals(change.observeMemory())) sources.accessChanged(owner);
            changeAccess(connection);
        }
    }

    public record Challenge(String code, OffsetDateTime expiresAt) {}

    @Transactional
    public void disable(String owner, UUID connection, long expectedVersion) {
        var current=mapper.lockConnection(owner,connection).filter(c -> c.id().equals(connection) && c.version()==expectedVersion)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "连接已变化，请刷新后核对"));
        if (!current.enabled()) return;
        mapper.lockOwnerConversations(owner);
        if (mapper.disable(current)!=1) throw missing();
        sources.accessChanged(owner);
        cancelPending(current.id());
    }

    @Transactional
    public void scope(String owner, UUID id, String guidance, Long revision) {
        mapper.lockThread(owner,id);
        var thread = mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        updateScope(thread, guidance, revision);
    }

    private void updateScope(ChannelMapper.Thread thread, String guidance, Long revision) {
        if (revision==null || revision!=thread.guidanceRevision())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "回复范围已变化，请核对最新内容");
        if (!thread.guidance().equals(guidance)) {
            if (mapper.guidance(thread.connectionId(), thread.conversationId(), guidance, revision)!=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "回复范围已变化，请核对最新内容");
            notices.invalidate(thread.conversationId());
            mapper.cancelPending(thread.connectionId(), thread.threadId());
        }
    }

    @Transactional
    public void answer(String owner, UUID id, UUID turn, String text) {
        if (!resolveQuestion(owner,id,turn,text))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条请示已处理或已失效");
    }

    /** The private owner may also take over this question without publishing a response. */
    @Transactional
    public boolean resolveQuestion(String owner, UUID id, UUID turn, String publicAnswer) {
        var connection = mapper.forEvent(owner,id).flatMap(c -> mapper.lockConnection(owner,c.id())).filter(Connection::enabled);
        origins.lock(owner);
        var item = mapper.lockInbound(owner, id).orElse(null);
        if (connection.isEmpty() || item==null || !"ASK".equals(item.decision()) || !turn.equals(item.turnId())
                || item.grantVersion()!=connection.get().version() || !channels.channelReplyAllowed(owner,item)
                || !accounts.active(owner) || !mapper.eventMemoryCurrent(id,null,turn)) return false;
        mapper.cancelQuestion(id,turn);
        if (publicAnswer==null) {
            mapper.dismissQuestion(id);
            return true;
        }
        var thread = mapper.thread(owner,item.connectionId(),item.threadId()).orElseThrow(ChannelInbox::missing);
        String content = json.writeValueAsString(json.createObjectNode()
                .put("originalMessage", item.text())
                .put("ownerAnswerAuthorizedForThisConversation", publicAnswer));
        var receipt = channels.queueChannel(owner,item.connectionId(),thread.conversationId(),
                content, UUID.randomUUID(), false);
        mapper.continueQuestion(id, receipt.turnId());
        return true;
    }

    @Transactional
    public boolean currentReply(Connection observed,UUID id,boolean work) {
        var current=mapper.lockConnection(observed.ownerId(),observed.id()).orElseThrow();
        if (!sameBinding(current,observed) || !current.enabled() || current.version()!=observed.version()) return false;
        origins.lock(current.ownerId());
        if (!mapper.automatic(current.id(),id)) return false;
        if (work) {
            memory.lockVersion(current.ownerId());
            return notices.currentWorkDelivery(current.ownerId(),id) && mapper.workNoticeCurrent(id,current.id())
                    && accounts.active(current.ownerId());
        }
        var item=mapper.lockInbound(current.ownerId(),id).orElse(null);
        return item!=null && item.sendState()!=null && current.id().equals(item.connectionId())
                && java.util.Set.of("QUEUED","DISPATCHED","UNKNOWN").contains(item.sendState())
                && maySend(current,item) && accounts.active(current.ownerId());
    }

    private boolean maySend(Connection current, Inbound item) {
        if (!current.enabled() || item.grantVersion()!=current.version()
                || !channels.channelReplyAllowed(current.ownerId(),item)) return false;
        memory.lockVersion(current.ownerId());
        return mapper.eventMemoryCurrent(item.id(),item.privateTurnId(),item.turnId());
    }

    @Transactional
    public boolean claimSend(Connection observed, UUID id) {
        var current = mapper.lockConnection(observed.ownerId(),observed.id()).orElseThrow();
        if (!sameBinding(current,observed) || current.version()!=observed.version()
                || !mapper.outboxHead(current.id(),id)) return false;
        origins.lock(current.ownerId());
        var item = mapper.lockInbound(current.ownerId(), id).orElse(null);
        if (item==null || !current.id().equals(item.connectionId()) || !"QUEUED".equals(item.sendState())) return false;
        if (!mapper.automatic(current.id(),id) || !maySend(current,item)) {
            mapper.stopQueuedReply(id, "CANCELLED");
            return false;
        }
        return accounts.active(current.ownerId()) && mapper.claimReply(id,current)==1;
    }

    @Transactional
    public boolean claimWorkNotice(Connection observed, UUID id) {
        // A private question can originate on a different platform. Serialize both grants in route order.
        var current=mapper.lockConnections(observed.ownerId()).stream().filter(c -> c.id().equals(observed.id())).findFirst().orElseThrow();
        if (!sameBinding(current,observed) || !current.enabled() || current.version()!=observed.version()
                || !mapper.outboxHead(current.id(),id)) return false;
        origins.lock(current.ownerId());
        memory.lockVersion(current.ownerId());
        if (!accounts.active(current.ownerId())) return false;
        if (!mapper.automatic(current.id(),id) || !notices.currentWorkDelivery(current.ownerId(),id)) {
            mapper.cancelInvalidWorkNotice(id,current.id());
            return false;
        }
        if (mapper.claimWorkNotice(id,current.id()) == 1) return true;
        mapper.cancelInvalidWorkNotice(id,current.id());
        return false;
    }

    public static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到会话或请示");
    }

    public static ResponseStatusException inactive() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "请先开启应用连接");
    }
}
