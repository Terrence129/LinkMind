package com.linkmind.conversation.channel;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelReplies;
import com.linkmind.channel.ChannelTools;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.session.Session.Input;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session.Receipt;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.conversation.work.WorkInbox;
import com.linkmind.conversation.work.WorkView;
import com.linkmind.conversation.turn.Turn.WebSearch;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

import static com.linkmind.conversation.turn.TurnJournal.notFound;
import static com.linkmind.conversation.work.WorkView.workConflict;
import static com.linkmind.conversation.work.WorkView.workError;

@Service
public class ChannelTurns {
    private final ConversationMapper mapper;
    private final ChannelMapper channel;
    private final ChannelTools tools;
    private final ChannelReplies replies;
    private final NoticeMapper notices;
    private final TurnJournal journal;
    private final SessionService sessions;
    private final InputGuard guard;
    private final WorkInbox inbox;
    private final OriginMapper origins;
    private final java.util.List<LocalReply> localReplies;

    public interface LocalReply {
        boolean deliver(Turn turn, String text);
    }

    ChannelTurns(ConversationMapper mapper, ChannelMapper channel, ChannelTools tools, NoticeMapper notices,
                 TurnJournal journal, SessionService sessions, InputGuard guard, WorkInbox inbox, ChannelReplies replies,
                 OriginMapper origins, java.util.List<LocalReply> localReplies) {
        this.localReplies = java.util.List.copyOf(localReplies);
        this.origins=origins;
        this.replies = replies;
        this.mapper = mapper;
        this.channel = channel;
        this.tools = tools;
        this.notices = notices;
        this.journal = journal;
        this.sessions = sessions;
        this.guard = guard;
        this.inbox = inbox;
    }

    @Transactional
    public WorkView saveChannelSource(String owner, UUID id, UUID threadId, long version, String replyScope) {
        if (replyScope != null && !Session.validText(replyScope, 4000)) throw workError("请填写不超过 4000 字的事项回复范围");
        var connection = channel.lockThread(owner,threadId);
        origins.lock(owner);
        if (!origins.enabled(owner)) throw workConflict("请先恢复私人助手");
        if (!connection.enabled()) throw workConflict("请先在 Channel 开启外部会话");
        var item = inbox.ownWork(owner, id);
        var thread = channel.ownedThread(owner, threadId).filter(ChannelMapper.Thread::available).orElseThrow(TurnJournal::notFound);
        if (channel.ownerLink(owner,connection.id()).filter(link -> thread.threadId().equals(link.threadId())).isPresent()) {
            throw workError("已配对的私聊用于和私人助手对话，请选择其他会话");
        }
        var previous = channel.watch(threadId,id).orElse(null);
        if (previous != null && (!previous.workId().equals(id) || !previous.accountId().equals(connection.accountId()))) {
            throw workConflict("这个会话所属账号已变化");
        }
        if (item.closed()) throw workConflict("事项已结束");
        if (item.scopeGrantId()!=null || item.observation()) throw workConflict("范围观察不能添加渠道授权");
        if (previous != null && java.util.Objects.equals(previous.replyScope(), replyScope)) return inbox.workView(item);
        if (item.version() != version) throw workConflict();
        if (channel.saveWatch(new ChannelMapper.Watch(UUID.randomUUID(), id, threadId, connection.accountId(), replyScope)) != 1) {
            throw workConflict();
        }
        if (previous == null ? channel.watches(threadId).size()==1 : previous.replyScope()!=null) channel.cancelPending(thread.connectionId(), thread.threadId());
        return inbox.touchAndView(id);
    }

    @Transactional
    public WorkView removeChannelSource(String owner, UUID id, UUID threadId, long version) {
        channel.lockThread(owner,threadId);
        var item = inbox.ownWork(owner, id);
        var thread = channel.ownedThread(owner, threadId).orElseThrow(TurnJournal::notFound);
        var watch = channel.watch(threadId,id).filter(source -> source.workId().equals(id));
        if (watch.isEmpty()) return inbox.workView(item);
        if (item.version() != version) throw workConflict();
        channel.removeWatch(id, threadId);
        if (watch.orElseThrow().replyScope()!=null) channel.cancelPending(thread.connectionId(), thread.threadId());
        return inbox.touchAndView(id);
    }

    public boolean receiveWatchedChannel(String owner, ChannelMapper.Watch watch, UUID eventId, String text) {
        var item = inbox.lockOwnedWork(owner, watch.workId()).filter(ChannelTurns::watching).orElse(null);
        if (item == null || channel.watch(watch.conversationId(),watch.workId()).filter(current -> current.id().equals(watch.id())).isEmpty()) {
            return false;
        }
        inbox.receive(item, owner, "channel", eventId.toString(), text, item.question() == null);
        return true;
    }

    private static boolean watching(WorkAccess.Item item) {
        return item.state().equals("ACTIVE") || item.state().equals("WAITING");
    }

    /** The caller holds the connection lock until it commits the decision or dispatch claim. */
    public boolean channelReplyAllowed(String owner, ChannelMapper.Inbound inbound) {
        return owner.equals(inbound.ownerId()) && origins.current(owner,inbound.turnId())
                && (inbound.workId() == null || inbox.lockOwnedWork(owner, inbound.workId()).filter(ChannelTurns::watching).isPresent())
                && channel.mayReply(inbound);
    }

    @Transactional
    public Receipt queueChannel(String owner, UUID connection, UUID conversation, String text, UUID operation, boolean ownerChat) {
        origins.lock(owner);
        if (!origins.enabled(owner)) throw workConflict("请先恢复私人助手");
        var route = replies.current(owner,connection);
        var search = route.search() && (ownerChat || route.participantSearch()) ? WebSearch.AUTO : WebSearch.OFF;
        if (ownerChat) {
            var main = journal.ownedConversation(owner, conversation, true);
            if (!"MAIN".equals(main.entry())) throw notFound();
            var receipt = sessions.deliver(new Input(conversation, "MAIN", owner, route.choice(), text, operation), route.effort(), search);
            mapper.setDeferred(receipt.turnId());
            return receipt;
        }
        channel.ownedThread(owner, conversation).orElseThrow(TurnJournal::notFound);
        journal.lock(conversation);
        return sessions.deliver(new Input(conversation, "EXTERNAL", owner, route.choice(), text, operation), route.effort(), search);
    }

    public UUID startOwnerRequest(String owner, UUID connection, UUID groupTurn, UUID event, String text) {
        if (!origins.current(owner,groupTurn)) throw workConflict("原渠道请求已失效");
        var receipt = queueChannel(owner,connection,sessions.main(owner).id(),text,event,true);
        if (channel.bindOrigin(groupTurn,receipt.turnId()) != 1 || channel.decide(event,"OWNER",null)!=1)
            throw new IllegalStateException("Owner request changed while locked");
        return receipt.turnId();
    }

    public void observeChannelTurn(UUID turn) {
        journal.endTurn(turn, "COMPLETED", "EXTERNAL_OBSERVED");
    }

    private boolean finishNotice(Turn work, Step step) {
        if (!guard.externalInputCurrent(work) || !guard.callInputsCurrent(work,step)) {
            notices.finish(work.turnId(),"CANCELLED",null,null);
            journal.endTurn(work.turnId(),"CANCELLED","EXTERNAL_ACCESS_CHANGED");
            return false;
        }
        var notice = notices.running(work.turnId()).orElseThrow();
        var reply = mapper.listReplies(work.turnId()).stream().filter(r -> r.id().equals(step.assistant().id()))
                .map(Message::text).findFirst().orElse("");
        if (!Session.validText(reply,2000) || notice.forDispatch()) {
            notices.finish(work.turnId(),"FAILED",null,null);
            journal.endTurn(work.turnId(),"FAILED","EXTERNAL_REPLY_INVALID");
            return false;
        }
        if (notices.finish(work.turnId(),notice.mode(),reply,step.assistant().id()) == 1) return true;
        journal.endTurn(work.turnId(),"CANCELLED","EXTERNAL_ACCESS_CHANGED");
        return false;
    }

    public boolean queueChannelReply(Turn work, Step step, ChannelMapper.Connection connection) {
        if (!origins.current(work.owner(),work.turnId())) {
            journal.endTurn(work.turnId(),"CANCELLED","EXTERNAL_ACCESS_CHANGED");
            return false;
        }
        if (notices.internal(work.turnId())) return finishNotice(work,step);
        var origin = channel.originRoute(work.turnId());
        if (origin.isPresent()) {
            if ("pending".equals(channel.reviewState(work.turnId()).orElse(null))) return true;
            if (connection == null || !guard.callInputsCurrent(work,step)) {
                journal.endTurn(work.turnId(),"CANCELLED","EXTERNAL_ACCESS_CHANGED");
                return false;
            }
            var reply = mapper.listReplies(work.turnId()).stream()
                    .filter(m -> m.id().equals(step.assistant().id())).findFirst().orElse(null);
            if (reply == null || !Session.validText(reply.text(),20000)) {
                journal.endTurn(work.turnId(),"FAILED","EXTERNAL_REPLY_INVALID");
                return false;
            }
            int changed = origin.get() ? channel.queueGroupReply(work.turnId(),
                    tools.format(connection.application()).render(reply.text(),20000))
                    : channel.queueFollowUp(work.turnId(),reply.id());
            if (changed!=1) journal.endTurn(work.turnId(),"CANCELLED","EXTERNAL_ACCESS_CHANGED");
            return changed==1;
        }
        if (channel.privateContinuation(work.turnId())) {
            if (connection == null || !guard.callInputsCurrent(work,step)) {
                journal.endTurn(work.turnId(),"CANCELLED","EXTERNAL_ACCESS_CHANGED");
                return false;
            }
            var reply = mapper.listReplies(work.turnId()).stream()
                    .filter(m -> m.id().equals(step.assistant().id())).findFirst();
            if (reply.isEmpty() || !Session.validText(reply.get().text(),20000)
                    || channel.queuePrivateReply(work.turnId(),reply.get().id()) != 1) {
                journal.endTurn(work.turnId(),"FAILED","EXTERNAL_REPLY_INVALID");
                return false;
            }
            return true;
        }
        if (connection == null && guard.localAudience(work).isPresent()) {
            String text = mapper.listReplies(work.turnId()).stream()
                    .filter(reply -> reply.id().equals(step.assistant().id()))
                    .map(Message::text).findFirst().orElse("").strip();
            if (!Session.validText(text, 10000)) {
                journal.endTurn(work.turnId(), "FAILED", "EXTERNAL_REPLY_INVALID");
                return false;
            }
            if (guard.callInputsCurrent(work, step) && localReplies.stream().anyMatch(r -> r.deliver(work, text))) return true;
            journal.endTurn(work.turnId(), "CANCELLED", "EXTERNAL_ACCESS_CHANGED");
            return false;
        }
        var inbound = channel.turn(work.turnId());
        if (inbound.isEmpty() || connection == null || !connection.enabled()
                || !connection.id().equals(inbound.get().connectionId()) || connection.version() != inbound.get().grantVersion() || inbound.get().decision() != null
                || !channelReplyAllowed(work.owner(), inbound.get())) {
            journal.endTurn(work.turnId(), "CANCELLED", "EXTERNAL_ACCESS_CHANGED");
            return false;
        }
        if (!guard.callInputsCurrent(work, step)) {
            journal.endTurn(work.turnId(), "CANCELLED", "MATERIAL_UNAVAILABLE");
            return false;
        }
        String text = mapper.listReplies(work.turnId()).stream()
                .filter(reply -> reply.id().equals(step.assistant().id()))
                .map(Message::text).findFirst().orElse("").strip();
        int limit = inbound.get().ownerTurn() ? 20000 : 2000;
        if (!Session.validText(text, limit)) {
            if (!inbound.get().ownerTurn()) channel.decide(inbound.get().id(), "FAILURE", null);
            journal.endTurn(work.turnId(), "FAILED", "EXTERNAL_REPLY_INVALID");
            return false;
        }
        channel.decide(inbound.get().id(), "REPLY",
                tools.format(connection.application()).render(text,limit));
        return true;
    }
}
