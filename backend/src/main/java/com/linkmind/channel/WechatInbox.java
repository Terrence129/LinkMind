package com.linkmind.channel;

import com.linkmind.conversation.ConversationStore;
import com.linkmind.conversation.NoticeMapper;
import com.linkmind.conversation.NoticeService;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.social.CollaborationSources;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.linkmind.channel.WechatMapper.*;

@Service
class WechatInbox {
    private static final String LINK_PREFIX = "LinkMind-";
    private final WechatMapper mapper;
    private final ConversationStore conversations;
    private final NoticeMapper notices;
    private final NoticeService instructions;
    private final ObjectMapper json;
    private final CollaborationSources sources;
    private final MemoryService memory;

    WechatInbox(WechatMapper mapper, ConversationStore conversations, ObjectMapper json, NoticeMapper notices, NoticeService instructions,
                CollaborationSources sources, MemoryService memory) {
        this.mapper = mapper;
        this.conversations = conversations;
        this.json = json;
        this.notices = notices;
        this.instructions = instructions;
        this.sources = sources;
        this.memory = memory;
    }

    @Transactional
    public void receive(Connection observed, long cursor, WechatMessage message) {
        Connection current = mapper.lockConnection(observed.ownerId()).orElseThrow();
        if (!current.enabled() || current.version() != observed.version() || cursor <= current.cursor()) return;
        var link = mapper.ownerLink(current.ownerId()).orElse(null);
        if (message != null && linkCode(message.text().strip())) {
            mapper.advance(current.ownerId(), current.version(), cursor);
            if (link != null && message.text().strip().equals(link.challenge())
                    && "direct".equals(message.kind()) && message.thread().equals(link.challengeThreadId())
                    && message.sender().equals(message.thread()) && link.expiresAt().isAfter(OffsetDateTime.now())) {
                mapper.lockOwnerConversations(current.ownerId());
                mapper.link(current.ownerId(), message.thread());
                mapper.changeAccess(current.ownerId());
                mapper.cancelPending(current.ownerId(), null);
                mapper.cancelWorkNotices(current.ownerId());
            }
            return;
        }
        if (message != null && mapper.message(current.ownerId(), message.id()).isEmpty()) {
            var selected = ensureThread(current.ownerId(), new WechatDirectory.Peer(
                    message.thread(), message.kind(), message.title()));
            if (selected.kind().equals(message.kind())) {
                mapper.observeThread(current.ownerId(), message.thread());
                var content = json.createObjectNode().put("senderId", message.sender()).put("text", message.text());
                if (message.quote() != null) content.put("quote", message.quote());
                UUID id = UUID.randomUUID();
                boolean ownerMessage = link != null && "direct".equals(selected.kind()) && selected.threadId().equals(link.threadId())
                        && selected.threadId().equals(message.sender());
                Watch watch = ownerMessage ? null : mapper.watch(selected.conversationId()).orElse(null);
                var receipt = conversations.queueWechat(current.ownerId(),
                        ownerMessage ? conversations.main(current.ownerId()).id() : selected.conversationId(),
                        new Choice(current.provider(), current.model()),
                        ownerMessage ? message.text() : json.writeValueAsString(content), id, ownerMessage);
                mapper.admit(new Inbound(id, current.ownerId(), message.thread(), message.id(), message.sender(),
                        receipt.turnId(), current.version(), message.text(), null, null, null,
                        null, null, null, null, ownerMessage, watch == null ? null : watch.workId(), watch == null ? null : watch.id()));
                if (watch != null) {
                    var event = content.put("application", "wechat").put("conversation", selected.title())
                            .put("conversationKind", selected.kind()).put("replyHandledInWechat", watch.replyScope() != null);
                    boolean watching = watch.accountId().equals(current.accountId()) && conversations.receiveWatchedWechat(
                            current.ownerId(), watch, id, json.writeValueAsString(event));
                    if (!watching || watch.replyScope() == null) {
                        mapper.decide(id, "OBSERVE", null);
                        conversations.observeWechatTurn(receipt.turnId());
                    }
                }
                if ("group".equals(selected.kind())) {
                    observeGroup(current.ownerId(), receipt.turnId(), message);
                    instructions.refresh(current,selected.conversationId());
                }
            }
        }
        mapper.advance(current.ownerId(), current.version(), cursor);
    }

    @Transactional
    public void syncDirectory(Connection observed, WechatDirectory.Snapshot snapshot, OffsetDateTime started) {
        mapper.bindDirectory(observed);
        var saved = mapper.lockConnection(observed.ownerId()).orElseThrow(WechatInbox::missing);
        if (!saved.accountId().equals(observed.accountId()) || !saved.ownUsername().equals(observed.ownUsername())) return;

        syncPeers(saved.ownerId(), "direct", snapshot.direct(), snapshot.directComplete(), started);
        syncPeers(saved.ownerId(), "group", snapshot.groups(), snapshot.groupsComplete(), started);
        for (String departed : snapshot.departedGroups()) mapper.hideDepartedGroup(saved.ownerId(), departed, started);
    }

    private void syncPeers(String owner, String kind, List<WechatDirectory.Peer> peers,
                           boolean complete, OffsetDateTime started) {
        for (var peer : peers) {
            ensureThread(owner, peer);
            mapper.present(owner, peer.id(), kind, peer.title());
        }
        if (complete) mapper.hideMissing(owner, kind, peers.stream().map(WechatDirectory.Peer::id).toList(), started);
    }

    private WechatMapper.Thread ensureThread(String owner, WechatDirectory.Peer peer) {
        return mapper.thread(owner, peer.id()).orElseGet(() -> {
            var thread = new WechatMapper.Thread(owner, peer.id(), UUID.randomUUID(), peer.title(),
                    peer.kind(), "", null, true, null);
            mapper.createConversation(thread);
            mapper.createThread(thread);
            return thread;
        });
    }

    private void observeGroup(String owner, UUID turn, WechatMessage message) {
        mapper.registerGroupMemory(turn, UUID.randomUUID(), message.title());
        if (message.occurredAt() == null || message.sender().length() > 256 || message.id().length() > 512) return;
        mapper.groupMemoryFeed(turn).ifPresent(feed -> sources.observe(owner, feed, new CollaborationSources.Event(
                message.id(), message.sender(), message.sender(), message.occurredAt(), message.text(), null)));
    }

    private static boolean linkCode(String text) {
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
        mapper.lockConnection(owner).filter(Connection::enabled).orElseThrow(WechatInbox::inactive);
        var thread = mapper.ownedThread(owner, id).orElseThrow(WechatInbox::missing);
        if (!"direct".equals(thread.kind())) throw WechatInbox.missing();
        var expires = OffsetDateTime.now().plusMinutes(5);
        String code = LINK_PREFIX + UUID.randomUUID();
        mapper.challenge(owner, thread.threadId(), code, expires);
        return new Challenge(code, expires);
    }

    @Transactional
    public void unlink(String owner, UUID id) {
        mapper.lockConnection(owner).orElseThrow(WechatInbox::missing);
        var thread = mapper.ownedThread(owner, id).orElseThrow(WechatInbox::missing);
        var link = mapper.ownerLink(owner).orElseThrow(WechatInbox::missing);
        if (Objects.equals(link.threadId(), thread.threadId())) {
            mapper.lockOwnerConversations(owner);
            mapper.link(owner, null);
            mapper.changeAccess(owner);
            mapper.cancelPending(owner, null);
            mapper.cancelWorkNotices(owner);
        }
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
        mapper.lockConnection(owner).orElseThrow(WechatInbox::missing);
        var thread = mapper.ownedThread(owner, id).orElseThrow(WechatInbox::missing);
        if (!thread.guidance().equals(guidance)) {
            mapper.guidance(owner, id, guidance);
            notices.invalidate(id);
            mapper.cancelPending(owner, thread.threadId());
        }
    }

    @Transactional
    public void answer(String owner, UUID id, UUID turn, String text) {
        var connection = mapper.lockConnection(owner).filter(Connection::enabled).orElseThrow(WechatInbox::inactive);
        var item = mapper.lockInbound(owner, id).orElseThrow(WechatInbox::missing);
        if (!"ASK".equals(item.decision()) || !turn.equals(item.turnId()) || item.grantVersion() != connection.version()
                || !conversations.wechatReplyAllowed(owner, item)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条请示已处理或已失效");
        }
        var thread = mapper.thread(owner, item.threadId()).orElseThrow(WechatInbox::missing);
        String content = json.writeValueAsString(json.createObjectNode()
                .put("originalWechatMessage", item.text()).put("assistantQuestion", item.decisionText())
                .put("ownerAnswerAuthorizedForThisConversation", text));
        var receipt = conversations.queueWechat(owner, thread.conversationId(),
                new Choice(connection.provider(), connection.model()), content, UUID.randomUUID(), false);
        mapper.continueQuestion(id, receipt.turnId());
    }

    @Transactional
    public boolean claimSend(Connection observed, UUID id) {
        var current = mapper.lockConnection(observed.ownerId()).orElseThrow();
        var item = mapper.lockInbound(current.ownerId(), id).orElseThrow();
        if (!"QUEUED".equals(item.sendState())) return false;
        if (!current.enabled() || item.grantVersion() != current.version() || !conversations.wechatReplyAllowed(current.ownerId(), item)) {
            mapper.sendState(id, "CANCELLED", null, null);
            return false;
        }
        memory.lockVersion(current.ownerId());
        if (!mapper.replyMemoryCurrent(item.turnId())) {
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

    static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到微信会话或请示");
    }

    static ResponseStatusException inactive() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "请先开启微信自动回复");
    }
}
