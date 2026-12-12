package com.linkmind.channel;

import com.linkmind.channel.archive.ArchiveMapper;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.social.CollaborationSources;
import com.linkmind.model.ModelCatalog.Choice;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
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
        /** Stable within this connection. Omit when the adapter cannot verify cross-thread identity. */
        default boolean verifiedSender() { return false; }
        String text();
        String quote();
        OffsetDateTime occurredAt();
        boolean addressed();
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
    private final MemoryService memory;
    private final ArchiveMapper archive;

    ChannelInbox(ChannelMapper mapper, SessionService sessions, ChannelTurns channels, ObjectMapper json, NoticeMapper notices, NoticeService instructions,
                CollaborationSources sources, MemoryService memory, ArchiveMapper archive) {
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
    public void changed(Connection observed,long cursor,String thread,String id) {
        var current=mapper.lockConnection(observed.ownerId()).orElseThrow();
        if (!sameBinding(current,observed) || !current.enabled() || current.version()!=observed.version() || cursor<=current.cursor()) return;
        archive.changed(current.ownerId(),thread,id,cursor);
        archive.invalidate(current.ownerId(),thread,id);
        mapper.cancelChanged(current.ownerId(),thread,id);
        mapper.advance(current.ownerId(),current.version(),cursor);
    }

    @Transactional
    public void receive(Connection observed, long cursor, Incoming message) {
        Connection current = mapper.lockConnection(observed.ownerId()).orElseThrow();
        if (!sameBinding(current,observed) || !current.enabled() || current.version() != observed.version() || cursor <= current.cursor()) return;
        var link = mapper.ownerLink(current.ownerId()).orElse(null);
        if (message != null && linkCode(message.text().strip())) {
            mapper.advance(current.ownerId(), current.version(), cursor);
            if (link != null && message.text().strip().equals(link.challenge())
                    && "direct".equals(message.kind()) && message.thread().equals(link.challengeThreadId())
                    && message.verifiedSender() && !message.sender().isBlank()
                    && link.expiresAt().isAfter(OffsetDateTime.now())) {
                mapper.lockOwnerConversations(current.ownerId());
                mapper.link(current.ownerId(), message.thread(), message.sender());
                mapper.clearOwnerRequests(current.ownerId());
                mapper.changeAccess(current.ownerId());
                mapper.cancelPending(current.ownerId(), null);
                mapper.cancelWorkNotices(current.ownerId());
            }
            return;
        }
        if (message != null && mapper.message(current.ownerId(), message.thread(), message.id()).isEmpty()) {
            var selected = ensureThread(current.ownerId(), new Peer(
                    message.thread(), message.kind(), message.title()));
            if (selected.kind().equals(message.kind())) {
                mapper.observeThread(current.ownerId(), message.thread());
                var content = json.createObjectNode().put("threadId",message.thread()).put("senderId", message.sender()).put("text", message.text());
                if (message.quote() != null) content.put("quote", message.quote());
                UUID id = UUID.randomUUID();
                boolean owner = link != null && message.verifiedSender() && link.identifies(message.sender());
                boolean privateEntry = owner && "direct".equals(selected.kind()) && selected.threadId().equals(link.threadId());
                boolean ownerAddressed = owner && "group".equals(selected.kind()) && message.addressed();
                var grants = mapper.permissions(current.ownerId()).orElseThrow();
                List<Watch> watches = privateEntry ? List.of() : mapper.watches(selected.conversationId());
                var responders = watches.stream().filter(w -> w.replyScope()!=null).toList();
                // A single reply authority per event. Never merge distinct scopes.
                Watch reply = responders.size()==1 ? responders.getFirst() : null;
                Watch primary = reply!=null ? reply : watches.isEmpty() ? null : watches.getFirst();
                boolean mayRespond = privateEntry || (message.addressed() &&
                        (watches.isEmpty() ? grants.receiveReplies() : reply!=null));
                if (!mayRespond && watches.isEmpty()) {
                    mapper.advance(current.ownerId(),current.version(),cursor);
                    return;
                }
                content.put("messageId",message.id());
                var receipt = mayRespond ? channels.queueChannel(current.ownerId(),
                        privateEntry ? sessions.main(current.ownerId()).id() : selected.conversationId(),
                        new Choice(current.provider(),current.model()),
                        privateEntry ? message.text() : json.writeValueAsString(content),id,privateEntry) : null;
                mapper.admit(new Inbound(id,current.ownerId(),message.thread(),message.id(),message.sender(),
                        receipt==null ? null : receipt.turnId(),current.version(),message.text(),null,null,null,
                        null,null,null,null,privateEntry,primary==null ? null : primary.workId(),primary==null ? null : primary.id(),ownerAddressed,null,null));
                boolean accepted = watches.isEmpty();
                for (var watch : watches) {
                    mapper.deliver(id,watch.workId(),watch.id());
                    var event=content.put("application",current.application()).put("conversation",selected.title())
                            .put("conversationKind",selected.kind()).put("replyHandledInChannel",mayRespond);
                    boolean watching=watch.accountId().equals(current.accountId()) && channels.receiveWatchedChannel(
                            current.ownerId(),watch,id,json.writeValueAsString(event));
                    if (watch==reply && watching) accepted=true;
                }
                if (!mayRespond || !accepted) {
                    mapper.decide(id,"OBSERVE",null);
                    if (receipt!=null) channels.observeChannelTurn(receipt.turnId());
                }
                if (accepted && ownerAddressed && receipt!=null && mapper.ownerRequestAllowed(receipt.turnId())) {
                    // Record the group input once. Only the bound owner turn runs a model.
                    channels.startOwnerRequest(current.ownerId(),new Choice(current.provider(),current.model()),
                            receipt.turnId(),id,message.text());
                }
                if (!privateEntry && receipt!=null && accepted && grants.recordMemory() && "group".equals(selected.kind()))
                    observeGroup(current.ownerId(),receipt.turnId(),message);
                if (!privateEntry && receipt!=null) instructions.refresh(current,selected.conversationId());
            }
        }
        mapper.advance(current.ownerId(), current.version(), cursor);
    }

    private static boolean sameBinding(Connection current,Connection observed) {
        return current.application().equals(observed.application()) && current.accountId().equals(observed.accountId())
                && current.ownUsername().equals(observed.ownUsername());
    }

    @Transactional
    public void syncDirectory(Connection observed,List<DirectoryPage> pages,java.util.Set<String> departed,OffsetDateTime started) {
        mapper.bindDirectory(observed);
        var saved = mapper.lockConnection(observed.ownerId()).orElseThrow(ChannelInbox::missing);
        if (!sameBinding(saved,observed)) return;
        String owner=saved.ownerId();
        for (var page:pages) {
            for (var peer:page.peers()) {
                if (!page.kind().equals(peer.kind())) throw new IllegalArgumentException();
                ensureThread(owner,peer);
                mapper.present(owner,peer.id(),page.kind(),peer.title());
            }
            if (page.complete()) mapper.hideMissing(owner,page.kind(),page.peers().stream().map(Peer::id).toList(),started);
        }
        for (String id:departed) mapper.hideDepartedGroup(owner,id,started);
        mapper.cancelUnavailable(owner);
    }

    private ChannelMapper.Thread ensureThread(String owner, Peer peer) {
        return mapper.thread(owner, peer.id()).orElseGet(() -> {
            var thread = new ChannelMapper.Thread(owner, peer.id(), UUID.randomUUID(), peer.title(),
                    peer.kind(), "", null, true, null);
            mapper.createConversation(thread);
            mapper.createThread(thread);
            return thread;
        });
    }

    private void observeGroup(String owner, UUID turn, Incoming message) {
        mapper.registerGroupMemory(turn, UUID.randomUUID(), message.title());
        if (message.occurredAt() == null || message.sender().length() > 256 || message.id().length() > 512) return;
        mapper.groupMemoryFeed(turn).ifPresent(feed -> sources.observe(owner, feed, new CollaborationSources.Event(
                message.id(), message.sender(), message.sender(), message.occurredAt(), message.text(), null)));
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
        mapper.lockConnection(owner).filter(Connection::enabled).orElseThrow(ChannelInbox::inactive);
        var thread = mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        if (!"direct".equals(thread.kind())) throw ChannelInbox.missing();
        var expires = OffsetDateTime.now().plusMinutes(5);
        String code = LINK_PREFIX + UUID.randomUUID();
        mapper.challenge(owner, thread.threadId(), code, expires);
        return new Challenge(code, expires);
    }

    @Transactional
    public void unlink(String owner, UUID id) {
        mapper.lockConnection(owner).orElseThrow(ChannelInbox::missing);
        var thread = mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        var link = mapper.ownerLink(owner).orElseThrow(ChannelInbox::missing);
        if (Objects.equals(link.threadId(), thread.threadId())) {
            mapper.lockOwnerConversations(owner);
            mapper.link(owner, null, null);
            mapper.clearOwnerRequests(owner);
            mapper.changeAccess(owner);
            mapper.cancelPending(owner, null);
            mapper.cancelWorkNotices(owner);
        }
    }

    @Transactional
    public void permissions(String owner, ChannelMapper.Permissions change, ChannelMapper.Access resource) {
        var connection=mapper.lockConnection(owner).orElseThrow(ChannelInbox::missing);
        if (change==null || change.version()!=connection.version() || mapper.permissionsChange(owner,change)!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"连接权限已变化，请核对最新设置");
        if (resource!=null && mapper.accessChange(owner,resource)!=1)
            throw missing();
        mapper.cancelPending(owner,null);
        mapper.cancelWorkNotices(owner);
    }

    public record Challenge(String code, OffsetDateTime expiresAt) {}

    @Transactional
    public void disable(String owner, Long expectedVersion) {
        var found = mapper.lockConnection(owner);
        if (found.isEmpty() || (expectedVersion != null && found.get().version() != expectedVersion)) return;
        mapper.lockOwnerConversations(owner);
        mapper.disable(owner);
        mapper.cancelPending(owner, null);
        mapper.cancelWorkNotices(owner);
    }

    @Transactional
    public void scope(String owner, UUID id, String guidance) {
        mapper.lockConnection(owner).orElseThrow(ChannelInbox::missing);
        var thread = mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        if (!thread.guidance().equals(guidance)) {
            mapper.guidance(owner, id, guidance);
            notices.invalidate(id);
            mapper.cancelPending(owner, thread.threadId());
        }
    }

    @Transactional
    public void answer(String owner, UUID id, UUID turn, String text) {
        var connection = mapper.lockConnection(owner).filter(Connection::enabled).orElseThrow(ChannelInbox::inactive);
        var item = mapper.lockInbound(owner, id).orElseThrow(ChannelInbox::missing);
        if (!"ASK".equals(item.decision()) || !turn.equals(item.turnId()) || item.grantVersion() != connection.version()
                || !channels.channelReplyAllowed(owner, item)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条请示已处理或已失效");
        }
        var thread = mapper.thread(owner, item.threadId()).orElseThrow(ChannelInbox::missing);
        String content = json.writeValueAsString(json.createObjectNode()
                .put("originalMessage", item.text()).put("assistantQuestion", item.decisionText())
                .put("ownerAnswerAuthorizedForThisConversation", text));
        var receipt = channels.queueChannel(owner, thread.conversationId(),
                new Choice(connection.provider(), connection.model()), content, UUID.randomUUID(), false);
        mapper.continueQuestion(id, receipt.turnId());
    }

    @Transactional
    public boolean claimSend(Connection observed, UUID id) {
        var current = mapper.lockConnection(observed.ownerId()).orElseThrow();
        var item = mapper.lockInbound(current.ownerId(), id).orElseThrow();
        if (!"QUEUED".equals(item.sendState())) return false;
        if (!current.enabled() || item.grantVersion() != current.version() || !channels.channelReplyAllowed(current.ownerId(), item)) {
            mapper.sendState(id, "CANCELLED", null, null);
            return false;
        }
        memory.lockVersion(current.ownerId());
        UUID source = mapper.ownerExecution(item.id()).orElse(item.privateTurnId()==null ? item.turnId() : item.privateTurnId());
        if (!sameBinding(current,observed) || !mapper.replyMemoryCurrent(source)) {
            mapper.sendState(id, "CANCELLED", null, null);
            return false;
        }
        mapper.sendState(id, "DISPATCHED", null, null);
        return true;
    }

    @Transactional
    public boolean claimWorkNotice(Connection observed, UUID id) {
        mapper.lockConnection(observed.ownerId()).orElseThrow();
        memory.lockVersion(observed.ownerId());
        if (mapper.claimWorkNotice(id) == 1) return true;
        mapper.cancelQueuedWorkNotice(id);
        return false;
    }

    public static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到会话或请示");
    }

    public static ResponseStatusException inactive() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "请先开启应用连接");
    }
}
