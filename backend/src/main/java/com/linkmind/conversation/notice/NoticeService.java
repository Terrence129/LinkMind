package com.linkmind.conversation.notice;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.work.WorkDelivery;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.session.Session;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class NoticeService {
    private final NoticeMapper notices;
    private final WorkDelivery workDelivery;
    private final OriginMapper origins;
    private final NoticeAuthority authority;
    private final ChannelTurns channels;
    private final ChannelMapper channel;
    private final ObjectMapper json;
    private final AccountAccess accounts;

    NoticeService(NoticeMapper notices, OriginMapper origins, ChannelTurns channels,
                  ChannelMapper channel, ObjectMapper json, AccountAccess accounts, NoticeAuthority authority, WorkDelivery workDelivery) {
        this.workDelivery=workDelivery;
        this.authority=authority;
        this.accounts = accounts;
        this.notices = notices;
        this.origins = origins;
        this.channels = channels;
        this.channel = channel;
        this.json = json;
    }

    public List<NoticeMapper.Notice> list(String owner,UUID main) {
        return notices.list(owner,main).stream().map(n -> authority.forReader(owner,n,true)).toList();
    }

    public Optional<NoticeMapper.Notice> find(String owner,UUID id) {
        return notices.find(owner,id).map(n -> authority.forReader(owner,n,true));
    }

    public record Action(long version, String action, String answer) {}

    @Transactional
    public NoticeMapper.Notice review(String owner, UUID id, Action action) {
        var n = notices.find(owner,id).orElseThrow(NoticeService::conflict);
        var connection = channel.lockThread(owner,n.target());
        origins.lock(owner);
        // The invalidation sweep can win while a review is open. Return its terminal
        // receipt without reapplying the approval or changing any authorization.
        if ("APPROVE".equals(action.action()) && "CANCELLED".equals(n.state()) && n.version()-1==action.version())
            return authority.forReader(owner,n,true);
        if (n.version()!=action.version()) throw conflict();
        if ("CANCEL".equals(action.action())) {
            if (notices.cancel(id,n.version())!=1) throw conflict();
        } else {
            boolean answer = "QUESTION".equals(n.state()) && "ANSWER".equals(action.action());
            if (!answer && !("REVIEW".equals(n.state()) && "APPROVE".equals(action.action()))) throw conflict();
            if (answer && !Session.validText(action.answer(),2000)) throw conflict();
            if (!notices.committed(n.sourceTurn())) throw conflict();
            if (!valid(owner,n)) {
                notices.cancel(id,n.version());
            } else if (n.forDispatch()) {
                if (notices.approveDispatch(id,n.version())!=1) throw conflict();
            } else {
                var instruction = json.createObjectNode().put("mode",n.mode()).put("approvedMaterial",n.material());
                var composition=json.readTree(n.composition());
                if (composition.hasNonNull("replyTo")) instruction.set("quoting",composition.get("replyTo"));
                if (composition.hasNonNull("mentions")) instruction.set("nativeMentions",composition.get("mentions"));
                if (answer) {
                    var prior = json.readTree(notices.payload(n.targetTurn()));
                    var decisions = instruction.putArray("clarifications");
                    prior.path("clarifications").forEach(decisions::add);
                    decisions.add(json.valueToTree(Map.of("question",n.output(),"decision",action.answer())));
                }
                if (n.workId()!=null) instruction.put("workScope",channel.watch(n.target(),n.workId()).orElseThrow().replyScope());
                enqueue(connection,n,json.writeValueAsString(instruction));
            }
        }
        return find(owner,id).orElseThrow();
    }

    @Transactional
    public void activate(String owner,NoticeMapper.Notice n) {
        channel.lockThread(owner,n.target());
        origins.lock(owner);
        if (notices.automatic(n.id(),n.version())) review(owner,n.id(),new Action(n.version(),"APPROVE",null));
    }

    // Only private drafts and assessments can be re-evaluated after a new target input.
    @Transactional
    public void refresh(ChannelMapper.Connection connection, UUID target) {
        notices.affected(target).ifPresent(n -> {
            if (n.forDispatch() || "QUESTION".equals(n.state()) || n.targetTurn()==null
                    || !notices.authorized(n.id(),n.version(),false) || !authority.permits(connection.ownerId(),n)) {
                notices.cancel(n.id(),n.version());
                return;
            }
            enqueue(connection,n,notices.payload(n.targetTurn()));
        });
    }

    private void enqueue(ChannelMapper.Connection connection, NoticeMapper.Notice n, String payload) {
        var queued = channels.queueChannel(connection.ownerId(),connection.id(),n.target(),
                payload,UUID.randomUUID(),false);
        if (notices.start(n.id(),n.version(),queued.turnId())!=1) throw conflict();
        notices.attempted(queued.turnId(),n.id(),n.version()+1);
    }

    private boolean valid(String owner, NoticeMapper.Notice n) {
        var locked=notices.lockDelivery(n.id());
        return locked.contains(n.mainId()) && locked.contains(n.target()) && authority.permits(owner,n)
                && notices.current(n.id(),n.version())
                && (!channel.ownerIngress(n.sourceTurn()) || channel.ownerTurnAllowed(n.sourceTurn()));
    }

    private boolean lockRoutes(ChannelMapper.Connection expected, NoticeMapper.Notice n) {
        return channel.lockNoticeRoutes(expected.ownerId(),expected.id(),n.sourceTurn()).stream()
                .anyMatch(c -> c.enabled() && c.id().equals(expected.id()) && c.version()==expected.version()
                        && c.accountId().equals(expected.accountId()));
    }

    @Transactional
    public boolean claim(ChannelMapper.Connection expected, NoticeMapper.Notice n,String payload) {
        if (!lockRoutes(expected,n) || !channel.outboxHead(expected.id(),n.id())) return false;
        origins.lock(expected.ownerId());
        if (notices.find(expected.ownerId(),n.id()).filter(n::equals).isEmpty()) return false;
        if (!channel.automatic(expected.id(),n.id()) || !n.forDispatch() || !valid(expected.ownerId(),n)
                || n.workId()!=null && workDelivery.repeatedEffect(n.id())
                || !Session.validText(n.output(),2000) || !n.material().equals(n.output())) {
            notices.cancel(n.id(),n.version());
            return false;
        }
        return accounts.active(expected.ownerId()) && notices.claim(n.id(),n.version(),payload)==1;
    }

    // Only the winning READY claim may reach a transport. Polling never uses this path.
    @Transactional
    public boolean currentDispatch(ChannelMapper.Connection expected, NoticeMapper.Notice ready) {
        String owner = expected.ownerId();
        if (!"READY".equals(ready.state()) || !lockRoutes(expected,ready)) return false;
        origins.lock(owner);
        var n = notices.find(owner,ready.id()).orElse(null);
        return n!=null && "DISPATCHED".equals(n.state()) && n.version()==ready.version()+1
                && n.sourceTurn().equals(ready.sourceTurn()) && n.target().equals(ready.target())
                && n.threadId().equals(ready.threadId()) && n.mode().equals(ready.mode())
                && n.material().equals(ready.material()) && n.forDispatch()
                && channel.forThread(owner,n.target()).filter(c -> c.id().equals(expected.id())).isPresent()
                && channel.automatic(expected.id(),n.id()) && valid(owner,n) && accounts.active(owner);
    }

    @Transactional
    public void receipt(UUID id, DeliveryReceipt result) {
        if (notices.receipt(id,result)==1 && "ACCEPTED".equals(result.state())) notices.recordOutbound(id);
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"指令或授权已经变化，请核对最新状态");
    }
}
