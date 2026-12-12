package com.linkmind.conversation;

import com.linkmind.channel.WechatMapper;
import com.linkmind.local.LocalAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** The database is the queue. Each wake-up is consumed in the transaction that records its input. */
@Component
record WorkWakeups(ConversationSchema schema, LocalAccess access, WorkMapper work, ConversationStore store,
                   NoticeMapper notices, WechatMapper wechat) {
    private static final Logger log = LoggerFactory.getLogger(WorkWakeups.class);

    @Scheduled(fixedDelay = 2000)
    public void poll() {
        if (!schema.isReady()) return;
        for (String owner : access.owners()) {
            for (var alarm : work.due(owner)) attempt(() -> store.wake(owner,alarm));
            notices.recover(owner);
            for (var n : notices.active(owner)) {
                if (!notices.current(n.id(),n.version())
                        || (wechat.ownerIngress(n.sourceTurn()) && !wechat.ownerTurnAllowed(n.sourceTurn())))
                    notices.cancel(n.id(),n.version());
            }
            for (var result : notices.pending(owner)) attempt(() -> store.returnNotice(owner,result.id()));
        }
    }

    private void attempt(Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) {
            log.warn("Pending work input will be retried ({})",failure.getClass().getSimpleName());
        }
    }
}
