package com.linkmind.connector.execution;

import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.connector.ConnectorInbox;
import com.linkmind.account.AccountAccess;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.*;

@Component
class ConnectorJobs {
    private final ConnectorMapper db;
    private final ConnectorInbox inbox;
    private final AccountAccess access;
    private final ConversationSchema schema;
    private final ConnectorActions actions;
    private final TransactionTemplate tx;
    private final ExecutorService queries=Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots=new Semaphore(4);

    ConnectorJobs(ConnectorMapper db,ConnectorInbox inbox,AccountAccess access,ConversationSchema schema,
                  ConnectorActions actions,TransactionTemplate tx) {
        this.db=db;
        this.inbox=inbox;
        this.access=access;
        this.schema=schema;
        this.actions=actions;
        this.tx=tx;
    }

    @Scheduled(fixedDelay=2000)
    public void poll() {
        if (!schema.isReady()) return;
        var owners=access.owners();
        if (owners.isEmpty()) return;
        var runnable=db.runnableOwners(owners);
        for (var owner:owners) {
            if (!runnable.contains(owner)) continue;
            db.recover(owner);
            for (var op:db.waiting(owner)) {
                try {
                    tx.executeWithoutResult(s->inbox.resume(op));
                } catch (RuntimeException error) {
                    LoggerFactory.getLogger(ConnectorJobs.class).warn("Connector continuation pending: {}",error.getClass().getSimpleName());
                }
            }
            for (var op:db.due(owner)) {
                if (!slots.tryAcquire()) break;
                queries.submit(()->{
                    try { actions.sample(op); }
                    finally { slots.release(); }
                });
            }
        }
    }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        if (!schema.isReady()) return;
        var owners=access.owners();
        if (owners.isEmpty()) return;
        for (var owner:db.pendingOwners(owners)) db.expire(owner);
    }

    @PreDestroy
    void shutdown() { queries.shutdownNow(); }
}
