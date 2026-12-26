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
    record Selection(UUID selected,List<AgentWorkMapper.Choice> choices,long selectionVersion) {}
    record Link(long version,UUID workId,long workVersion,long epoch,long myGrantVersion,long peerGrantVersion,
                Long selectionVersion) {}

    @GetMapping
    Selection selection(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID task) {
        UUID owner=UUID.fromString(accounts.requireWorkspace(request));
        return tx.execute(status->{
            rooms.lockRoom(owner.toString(),room.toString());
            var current=visible(owner,room,task);
            if (!current.canRevise() || !current.state().pending()) return new Selection(null,List.of(),0);
            agents.active(owner,room);
            return new Selection(db.selected(owner,task),db.choices(owner),db.selectionVersion(owner,task));
        });
    }

    private Task visible(UUID owner,UUID room,UUID task) {
        var row=tasks.lock(owner,room,task);
        if (row==null) throw denied();
        return row.view();
    }

    @PutMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void select(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID task,@RequestBody Link link) {
        UUID owner=UUID.fromString(accounts.requireWorkspace(request));
        tx.executeWithoutResult(status->{
            var access=rooms.lockRoom(owner.toString(),room.toString());
            var current=visible(owner,room,task);
            var now=tasks.now();
            if (current.version()!=link.version() || !current.canRevise() || !current.state().pending()
                    || !current.expiresAt().isAfter(now) || current.startAt()!=null && !current.startAt().isAfter(now))
                throw changed();
            agents.checkScope(owner,current.other(owner),room,access.epoch(),link.epoch(),
                    link.myGrantVersion(),link.peerGrantVersion(),false);
            if (link.selectionVersion()==null || db.advance(owner,task,link.selectionVersion())!=1) throw changed();
            db.stop(owner,task);
            if (link.workId()!=null) {
                var item=inbox.lockOwnedWork(owner.toString(),link.workId()).orElseThrow(Delegation::denied);
                if (!eligible(item,link.workVersion())) throw denied();
                db.subscribe(owner,task,current.version(),link.myGrantVersion(),link.peerGrantVersion(),item.id(),item.version());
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
        // Leave a busy pair pending. The next poll rechecks both grants and the latest event.
        if (event==null || !notifications.reservePair(event.owner(),event.peer())) return false;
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
