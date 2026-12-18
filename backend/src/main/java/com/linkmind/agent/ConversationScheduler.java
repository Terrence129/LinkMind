package com.linkmind.agent;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnQueue;
import com.linkmind.account.AccountAccess;
import com.linkmind.model.ModelClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Component
public class ConversationScheduler {
    private static final Logger log = LoggerFactory.getLogger(ConversationScheduler.class);
    // Turns this process queues or releases wake the next tick. The idle check finds those of other processes.
    private static final Duration IDLE_CHECK = Duration.ofSeconds(1);
    private final IdleCheck queuedTurns = new IdleCheck(IDLE_CHECK);
    private final IdleCheck orphans = new IdleCheck(IDLE_CHECK);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<UUID, Turn> active = new ConcurrentHashMap<>();
    private final UUID worker = UUID.randomUUID();
    private final boolean cleanup;
    private final UUID cleanupScope;
    private final ConversationSchema schema;
    private final TurnQueue queue;
    private final ModelClient model;
    private final ConversationExecutor loop;
    private final AccountAccess access;

    public ConversationScheduler(ConversationSchema schema, TurnQueue queue, ModelClient model,
                                ConversationExecutor loop, AccountAccess access,
                                @Value("${linkmind.events.cleanup}") boolean cleanup,
                                @Value("${linkmind.events.cleanup-scope}") String cleanupScope) {
        this.loop = loop;
        this.cleanup = cleanup;
        this.cleanupScope = cleanupScope.isBlank() ? null : UUID.fromString(cleanupScope);
        this.schema = schema;
        this.queue = queue;
        this.model = model;
        this.access = access;
    }

    @Scheduled(fixedDelay = 150)
    void poll() {
        // This fixed-delay poller is the only producer. PostgreSQL enforces the shared limit.
        if (!schema.isReady() || active.size() >= TurnQueue.CAPACITY || !queuedTurns.due()) return;
        boolean waiting = queue.hasQueuedTurns();
        queuedTurns.done(waiting);
        if (!waiting) return;
        var owners = access.owners();
        if (owners.isEmpty()) return;
        while (active.size() < TurnQueue.CAPACITY) {
            Optional<Turn> job;
            try {
                job = queue.claim(owners, worker);
            } catch (RuntimeException failure) {
                log.debug("Session queue temporarily unavailable ({})", failure.getClass().getSimpleName());
                return;
            }
            if (job.isEmpty()) return;
            Turn turn = job.get();
            model.begin(turn.turnId());
            active.put(turn.turnId(), turn);
            workers.execute(() -> run(turn));
        }
    }

    @TransactionalEventListener(fallbackExecution = true)
    void queued(Turn.Queued event) {
        queuedTurns.wake();
    }

    private void run(Turn turn) {
        try {
            loop.run(turn, workers);
        } catch (RuntimeException failure) {
            log.error("Execution failed for turn {} ({})", turn.turnId(), failure.getClass().getSimpleName());
            try {
                queue.fail(turn, "EXECUTION_ERROR");
            } catch (RuntimeException unavailable) {
                log.error("Could not save terminal state for turn {} ({})", turn.turnId(), unavailable.getClass().getSimpleName());
            }
        } finally {
            active.remove(turn.turnId());
            model.end(turn.turnId());
            queue.release(turn, worker);
            // A turn that ended with unsettled calls is an orphan once released.
            orphans.wake();
        }
    }

    @Scheduled(fixedDelay = 350)
    void maintainWorkers() {
        if (!schema.isReady()) return;
        boolean checkOrphans = orphans.due();
        if (active.isEmpty() && !checkOrphans) return;
        Set<String> owners = access.owners();
        for (Turn turn : active.values()) {
            var through = owners.contains(turn.owner()) ? queue.renew(turn, worker) : Optional.<Long>empty();
            through.ifPresentOrElse(cursor -> model.steer(turn.turnId(), cursor), () -> model.cancel(turn.turnId()));
        }
        if (!checkOrphans) return;
        int batch = 0;
        while (batch < 10 && !owners.isEmpty() && queue.interruptOrphan(owners)) {
            batch++; // Each orphan is reconciled in its own transaction.
        }
        orphans.done(batch == 10);
    }

    @Scheduled(fixedDelayString = "${linkmind.events.cleanup-interval-ms}")
    void maintainEvents() {
        if (!schema.isReady()) return;
        queue.initializeRetention();
        if (cleanup) {
            for (int batch = 0; batch < 10 && queue.pruneEvents(cleanupScope) != 0; batch++) {
                // Each batch advances the replay watermark in the same transaction as its delete.
            }
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
