package com.linkmind.channel.im.agents;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.im.ImService;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.conversation.work.WorkInbox;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

import static com.linkmind.channel.im.agents.Delegation.*;

/** One-shot delivery through the ordinary Work inbox. Never transports goals, peer text or calendar contents. */
@RestController
@RequestMapping("/api/im/rooms/{room}/tasks/{task}/work")
record AgentWork(AccountAccess accounts, AgentRooms agents, ImService rooms, DelegationMapper tasks,
                 AgentWorkMapper db, AgentMapper notifications, WorkInbox inbox, WorkAccess work,
                 TransactionTemplate tx, ConversationSchema schema) {
    record Selection(UUID selected,List<AgentWorkMapper.Choice> choices) {}
    record Link(long version,UUID workId,long workVersion) {}

    @GetMapping
    Selection selection(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID task) {
        UUID owner=UUID.fromString(accounts.requireWorkspace(request));
        return tx.execute(status->{
            var current=visible(owner,room,task);
            if (!current.state().pending()) return new Selection(null,List.of());
            agents.active(owner,room);
            return new Selection(db.selected(owner,task),db.choices(owner));
        });
    }

    private Task visible(UUID owner,UUID room,UUID task) {
        rooms.lockRoom(owner.toString(),room.toString());
        var row=tasks.lock(owner,room,task);
        if (row==null) throw denied();
        return row.view();
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void select(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID task,@RequestBody Link link) {
        UUID owner=UUID.fromString(accounts.requireWorkspace(request));
        tx.executeWithoutResult(status->{
            var current=visible(owner,room,task);
            if (current.version()!=link.version()) throw changed();
            db.stop(owner,task);
            if (link.workId()!=null) {
                if (!current.state().pending() || !current.expiresAt().isAfter(tasks.now())) throw changed();
                var mine=agents.active(owner,room);
                var peer=agents.active(current.other(owner),room);
                var item=inbox.lockOwnedWork(owner.toString(),link.workId()).orElseThrow(Delegation::denied);
                if (!eligible(item,link.workVersion())) throw denied();
                db.subscribe(owner,task,current.version(),mine.version(),peer.version(),item.id(),item.version());
            }
            notifications.notifyOwner(owner);
        });
    }

    private boolean eligible(WorkAccess.Item item,long version) {
        return item!=null && item.ownerWeb() && !item.observation() && item.scopeGrantId()==null
                && item.version()==version && "WAITING".equals(item.state()) && item.question()==null
                && !work.pendingOrigin(item.originConversationId());
    }

    @Scheduled(initialDelay=5000,fixedDelay=5000)
    void deliver() {
        if (!schema.isReady()) return;
        for (int i=0;i<12;i++) {
            if (!Boolean.TRUE.equals(tx.execute(status->next()))) break;
        }
    }

    boolean next() {
        var event=db.take();
        if (event==null) return false;
        String owner=event.owner().toString();
        var item=inbox.lockOwnedWork(owner,event.work()).orElse(null);
        if (eligible(item,event.workVersion()) && db.deliver(event)==1) {
            String evidence="LinkMind IM 协作状态记录 "+event.task()+" 版本 "+event.version()+" 状态 "+event.state()
                    +"。仅供核对进度，不代表授权或外部预约。";
            inbox.receive(item,owner,"a2a",event.id().toString(),evidence,true);
        } else db.stop(event.owner(),event.task());
        notifications.notifyOwner(event.owner());
        return true;
    }
}
