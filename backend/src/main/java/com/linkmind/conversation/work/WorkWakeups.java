package com.linkmind.conversation.work;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.account.AccountAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** The database is the queue. Each wake-up is consumed in the transaction that records its input. */
@Component
final class WorkWakeups {
    private static final Logger log = LoggerFactory.getLogger(WorkWakeups.class);
    private final ConversationSchema schema;
    private final AccountAccess access;
    private final WorkMapper work;
    private final WorkInbox inbox;
    private final WorkService service;
    private final NoticeMapper notices;
    private final ChannelMapper channel;
    private final NoticeService instructions;
    private final WorkObservations observations;
    private final AtomicLong earliest=new AtomicLong(Long.MAX_VALUE);
    private WorkMapper.Alarm cursor;
    private long retryAt, maintenanceAt;

    WorkWakeups(ConversationSchema schema, AccountAccess access, WorkMapper work, WorkInbox inbox, WorkService service,
                NoticeMapper notices, ChannelMapper channel, NoticeService instructions, WorkObservations observations) {
        this.schema=schema;
        this.access=access;
        this.work=work;
        this.inbox=inbox;
        this.service=service;
        this.notices=notices;
        this.channel=channel;
        this.instructions=instructions;
        this.observations=observations;
    }

    record Deadline(OffsetDateTime at) {}

    // Only shorten the wait after commit. Restarts and other nodes need no in-memory signal.
    @TransactionalEventListener
    public void scheduled(Deadline deadline) {
        earliest.accumulateAndGet(deadline.at().toInstant().toEpochMilli(),Math::min);
    }

    // A restarted local service must not wait for an HTTP request to resume scheduled work.
    @Scheduled(fixedDelay = 30000)
    public void initialize() {
        if (schema.isReady()) return;
        // Spring starts this job after context refresh, once all migration hooks are registered.
        // Check the V1 owner boundary only. Pending queues may require a migration to even exist.
        try {
            if (work.workspaceInstalled() && access.owners().stream().anyMatch(work::hasWorkspace))
                schema.ensureReady();
        } catch (RuntimeException failure) {
            log.warn("Workspace recovery unavailable, retrying in 30s ({})",failure.getClass().getSimpleName());
        }
    }

    @Scheduled(fixedDelay=200)
    public synchronized void poll() {
        if (!schema.isReady()) return;
        long now=System.currentTimeMillis();
        if (now>=maintenanceAt) {
            maintenanceAt=now+2000;
            attempt(()->{
                for (var queue:work.maintenance()) {
                    if (access.active(queue.owner())) attempt(()->maintain(queue));
                }
            });
        }
        long hint=earliest.get();
        if (now<retryAt && now<hint) return;
        if (now>=hint) earliest.compareAndSet(hint,Long.MAX_VALUE);
        retryAt=now+2000;
        attempt(this::drain);
    }

    // A fixed upper time bound lets a sweep finish even under continuous ingress. Advance over
    // busy/invalid references and wrap to the head after the sweep. No claim is held between calls.
    private void drain() {
        var page=work.due(cursor);
        var queues=new LinkedHashMap<String,ArrayDeque<WorkMapper.Alarm>>();
        var accepted=new HashMap<String,Boolean>();
        var visited=new HashSet<WorkMapper.Alarm>();
        for (var alarm:page) {
            String owner=alarm.owner();
            if (owner==null || !accepted.computeIfAbsent(owner,access::active)) visited.add(alarm);
            else queues.computeIfAbsent(owner,k->new ArrayDeque<>()).add(alarm);
        }
        int remaining=24;
        for (int round=0;round<8 && remaining>0;round++) {
            for (var queue:queues.values()) {
                var alarm=queue.poll();
                if (alarm==null) continue;
                attempt(()->inbox.wake(alarm.owner(),alarm));
                visited.add(alarm);
                if (--remaining==0) break;
            }
        }
        for (var alarm:page) {
            if (!visited.contains(alarm)) break;
            cursor=alarm;
        }
        if (page.size()<48 && visited.size()==page.size()) cursor=null;
        else retryAt=0;
    }

    private void maintain(WorkMapper.Maintenance queue) {
        var owner=queue.owner();
        if (queue.expire()) attempt(() -> service.expireTriggers(owner));
        if (queue.settle())
            for (var id : work.endedChecks(owner)) attempt(() -> inbox.settleEndedCheck(owner,id));
        if (queue.observe()) attempt(() -> observations.poll(owner));
        if (queue.notice()) {
            notices.recover(owner);
            for (var n : notices.active(owner)) {
                if (!notices.current(n.id(),n.version())
                        || (channel.ownerIngress(n.sourceTurn()) && !channel.ownerTurnAllowed(n.sourceTurn())))
                    notices.cancel(n.id(),n.version());
                else if ("REVIEW".equals(n.state()) && notices.automatic(n.id(),n.version()))
                    attempt(() -> instructions.activate(owner,n));
            }
            for (var result : notices.pending(owner)) attempt(() -> inbox.returnNotice(result));
        }
    }

    private void attempt(Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            log.warn("Pending work input will be retried ({})",failure.getClass().getSimpleName());
        }
    }
}
