package com.linkmind.conversation;

import com.linkmind.channel.WechatMapper;
import com.linkmind.model.ModelCatalog.Choice;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class NoticeService {
    private final NoticeMapper notices;
    private final ConversationMapper conversations;
    private final ConversationStore store;
    private final WechatMapper wechat;
    private final ObjectMapper json;

    NoticeService(NoticeMapper notices, ConversationMapper conversations, ConversationStore store,
                  WechatMapper wechat, ObjectMapper json) {
        this.notices = notices;
        this.conversations = conversations;
        this.store = store;
        this.wechat = wechat;
        this.json = json;
    }

    public record Action(long version, String action, String answer) {}

    @Transactional
    public NoticeMapper.Notice review(String owner, UUID id, Action action) {
        var connection = wechat.lockConnection(owner).orElseThrow(NoticeService::conflict);
        var n = notices.find(owner,id).orElseThrow(NoticeService::conflict);
        if (n.version()!=action.version()) throw conflict();
        if ("CANCEL".equals(action.action())) {
            if (notices.cancel(id,n.version())!=1) throw conflict();
        } else {
            boolean answer = "QUESTION".equals(n.state()) && "ANSWER".equals(action.action());
            if (!answer && !("REVIEW".equals(n.state()) && "APPROVE".equals(action.action()))) throw conflict();
            if (answer && !WorkTools.text(action.answer(),2000)) throw conflict();
            if (!valid(n)) {
                notices.cancel(id,n.version());
            } else {
                var instruction = json.createObjectNode().put("mode",n.mode()).put("approvedMaterial",n.material());
                if (answer) {
                    var prior = json.readTree(notices.payload(n.targetTurn()));
                    var decisions = instruction.putArray("clarifications");
                    prior.path("clarifications").forEach(decisions::add);
                    decisions.add(json.valueToTree(Map.of("question",n.output(),"decision",action.answer())));
                }
                if (n.workId()!=null) instruction.put("workScope",wechat.watch(n.target()).orElseThrow().replyScope());
                enqueue(connection,n,json.writeValueAsString(instruction));
            }
        }
        return notices.find(owner,id).orElseThrow();
    }

    /** Called after an eligible new group input is queued, under the account and group locks.
     * The old proposal can no longer be dispatched. Only the original approved payload is reused. */
    @Transactional
    public void refresh(WechatMapper.Connection connection, UUID target) {
        notices.affected(target).ifPresent(n -> {
            if ("QUESTION".equals(n.state())) {
                notices.cancel(n.id(),n.version());
                return;
            }
            enqueue(connection,n,notices.payload(n.targetTurn()));
        });
    }

    private void enqueue(WechatMapper.Connection connection, NoticeMapper.Notice n, String payload) {
        var queued = store.queueWechat(connection.ownerId(),n.target(),new Choice(connection.provider(),connection.model()),
                payload,UUID.randomUUID(),false);
        if (notices.start(n.id(),n.version(),queued.turnId())!=1) throw conflict();
        notices.attempted(queued.turnId(),n.id(),n.version()+1);
    }

    private boolean valid(NoticeMapper.Notice n) {
        conversations.lockConversation(n.mainId()).orElseThrow();
        conversations.lockConversation(n.target()).orElseThrow();
        return notices.current(n.id(),n.version())
                && (!wechat.ownerIngress(n.sourceTurn()) || wechat.ownerTurnAllowed(n.sourceTurn()));
    }

    @Transactional
    public boolean claim(WechatMapper.Connection expected, NoticeMapper.Notice n, boolean member) {
        var connection = wechat.lockConnection(expected.ownerId());
        if (connection.filter(c -> c.enabled() && c.version()==expected.version()
                && c.accountId().equals(expected.accountId())).isEmpty() || !member
                || !Set.of("EXACT","SEND").contains(n.mode()) || !valid(n)
                || !WorkTools.text(n.output(),2000) || ("EXACT".equals(n.mode()) && !n.material().equals(n.output()))) {
            notices.cancel(n.id(),n.version());
            return false;
        }
        return notices.claim(n.id(),n.version())==1;
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"指令或授权已经变化，请核对最新状态");
    }
}
