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

/** The database is the queue. Each wake-up is consumed in the transaction that records its input. */
@Component
record WorkWakeups(ConversationSchema schema, AccountAccess access, WorkMapper work, WorkInbox inbox, WorkService service,
                   NoticeMapper notices, ChannelMapper channel, NoticeService instructions, WorkObservations observations) {
    private static final Logger log = LoggerFactory.getLogger(WorkWakeups.class);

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

    @Scheduled(fixedDelay = 2000)
    public void poll() {
        if (!schema.isReady()) return;
        var owners = access.owners();
        if (owners.isEmpty()) return;
        var runnable = work.runnableOwners(owners);
        for (String owner : owners) {
            if (!runnable.contains(owner)) continue;
            attempt(() -> service.expireTriggers(owner));
            for (var id : work.endedChecks(owner)) attempt(() -> inbox.settleEndedCheck(owner,id));
            attempt(() -> observations.poll(owner));
            for (var alarm : work.due(owner)) attempt(() -> inbox.wake(owner,alarm));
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
