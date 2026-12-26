package com.linkmind.conversation.connector;

import com.linkmind.connector.ConnectorMapper.Operation;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.conversation.work.WorkInbox;
import com.linkmind.conversation.work.WorkTriggerMapper;
import com.linkmind.model.ModelCatalog.Choice;
import org.springframework.stereotype.Component;
import java.util.Optional;

/** Called in a short transaction. External payloads stay out of owner messages and memory. */
@Component
public record ConnectorInbox(TurnJournal journal, InputGuard guard, WorkInbox inbox, SessionService sessions,
                             WorkAccess works, ConversationMapper conversations, ConnectorMapper db, WorkTriggerMapper triggers) {
    public boolean ownerActive(Operation op) {
        return guard.accounts().active(op.owner());
    }

    public boolean current(Operation op) {
        var worker=works.worker(op.conversation());
        worker.ifPresent(w->{
            journal.lock(w.mainId());
            if (!w.originConversationId().equals(w.mainId())) journal.lock(w.originConversationId());
        });
        journal.lock(op.conversation());
        return db.current(op) && works.worker(op.conversation()).map(w -> guard.validGrant(w)
                && !works.pendingOrigin(w.originConversationId()) && works.currentTrigger(op.turn())).orElse(true);
    }

    public boolean watching(Operation op) {
        var item=works.worker(op.conversation()).orElseThrow();
        journal.lock(item.mainId());
        if (!item.originConversationId().equals(item.mainId())) journal.lock(item.originConversationId());
        journal.lock(item.workerId());
        return works.worker(op.conversation()).filter(guard::validGrant)
                .filter(w->!w.closed() && !"PAUSED".equals(w.state()) && guard.channel().workDestinationCurrent(w.id())).isPresent();
    }

    public void changed(Operation op,long tick) {
        var w=works.worker(op.conversation()).orElseThrow();
        inbox.receive(w,op.owner(),"connector",op.id()+"-"+tick,
                (op.lastHash()==null ? "已取得首次快照，尚不能判断此前变化。" : "外部查询结果有变化。")
                    +"用 connector_describe 核对最新快照与覆盖范围，按当前委托判断是否提醒。记录号 "+op.id(),
                w.question()==null);
    }

    public void resume(Operation op) {
        boolean current=current(op);
        var fresh=db.lockOperation(op.owner(),op.id()).orElseThrow();
        if (!fresh.resume() || !fresh.state().equals(op.state())) return;
        if (!current) {
            db.consumed(op.id());
            return;
        }
        // current(op) already binds owner, conversation and turn. Owner UI lookups exclude workers.
        var previous=conversations.findScopedTurn(op.conversation(),op.turn()).orElseThrow();
        if (!previous.terminal() || db.consumed(op.id())!=1) return;
        var message="【应用连接回执】"+op.detail()+"。记录号 "+op.id()
                +"。用 connector_describe 查看该记录，按最新指令核对进度，勿重复已提交的操作。";
        var worker=works.worker(op.conversation());
        if (worker.isPresent()) {
            var w=worker.get();
            inbox.receive(w,op.owner(),"connector",op.id().toString(),message,w.question()==null);
        } else {
            var receipt=sessions.deliver(new Session.Input(op.conversation(),works.entry(op.conversation()),op.owner(),
                    new Choice(previous.provider(),previous.model()),message,op.id()), Optional.empty());
            guard.channel().inheritOrigin(op.turn(),receipt.turnId());
            db.receipt(op.id(),receipt.turnId());
            conversations.setDeferred(receipt.turnId());
        }
    }
}
