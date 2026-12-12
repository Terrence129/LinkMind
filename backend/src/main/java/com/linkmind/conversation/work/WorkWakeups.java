package com.linkmind.conversation.work;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.local.LocalAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** The database is the queue. Each wake-up is consumed in the transaction that records its input. */
@Component
record WorkWakeups(ConversationSchema schema, LocalAccess access, WorkMapper work, WorkInbox inbox,
                   NoticeMapper notices, ChannelMapper channel, NoticeService instructions) {
    private static final Logger log = LoggerFactory.getLogger(WorkWakeups.class);

    @Scheduled(fixedDelay = 2000)
    public void poll() {
        if (!schema.isReady()) return;
        for (String owner : access.owners()) {
            for (var alarm : work.due(owner)) attempt(() -> inbox.wake(owner,alarm));
            notices.recover(owner);
            for (var n : notices.active(owner)) {
                if (!notices.current(n.id(),n.version())
                        || (channel.ownerIngress(n.sourceTurn()) && !channel.ownerTurnAllowed(n.sourceTurn())))
                    notices.cancel(n.id(),n.version());
                else if ("REVIEW".equals(n.state()) && notices.automatic(n.id(),n.version()))
                    attempt(() -> instructions.activate(owner,n));
            }
            for (var result : notices.pending(owner)) attempt(() -> inbox.returnNotice(owner,result.id()));
        }
    }

    private void attempt(Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            log.warn("Pending work input will be retried ({})",failure.getClass().getSimpleName());
        }
    }
}
