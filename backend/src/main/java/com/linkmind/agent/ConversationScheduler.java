package com.linkmind.agent;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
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

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class ConversationScheduler {
    private static final Logger log = LoggerFactory.getLogger(ConversationScheduler.class);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    // One admission loop per instance. At most one extra drain may wait behind it.
    private final ExecutorService admission = Executors.newSingleThreadExecutor(Thread.ofVirtual().name("turn-admission").factory());
    private final AtomicBoolean pending = new AtomicBoolean();
    private final AtomicBoolean renewing = new AtomicBoolean();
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

    @TransactionalEventListener(fallbackExecution = true)
    void submitted(TurnJournal.Queued ignored) {
        signal();
    }

    // Other instances, crash recovery and lost hints use the same drain as in-process submissions.
    @Scheduled(fixedDelay = 1500)
    void signal() {
        if (!schema.isReady() || admission.isShutdown() || !pending.compareAndSet(false, true)) return;
        try {
            admission.execute(() -> {
                pending.set(false);
                try {
                    drain();
                } catch (RuntimeException failure) {
                    log.warn("Turn admission will retry ({})", failure.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException stopped) {
            pending.set(false);
            if (!admission.isShutdown()) throw stopped;
        }
    }

    private void drain() {
        if (active.size() >= TurnQueue.CAPACITY || !queue.hasQueuedTurns()) return;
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
            try {
                queue.release(turn, worker);
            } finally {
                signal();
            }
        }
    }

    // Fixed-delay tasks share Spring's scheduling thread when virtual threads are enabled.
    // A slow outbox sweep must not starve renewals. Never start a second pass while one is pending.
    @Scheduled(fixedRate = 350)
    void maintainWorkers() {
        if (!schema.isReady() || active.isEmpty() || !renewing.compareAndSet(false, true)) return;
        try {
            Set<String> owners = access.owners();
            for (Turn turn : active.values()) {
                var through = owners.contains(turn.owner()) ? queue.renew(turn, worker) : Optional.<Long>empty();
                through.ifPresentOrElse(cursor -> model.steer(turn.turnId(), cursor), () -> model.cancel(turn.turnId()));
            }
        } finally {
            renewing.set(false);
        }
    }

    // Orphan detection is independent of subsecond steering, even when no worker is running locally.
    @Scheduled(fixedDelay = 2000)
    void recover() {
        if (!schema.isReady()) return;
        var owners = access.owners();
        if (owners.isEmpty()) return;
        for (int batch = 0; batch < 10 && queue.interruptOrphan(owners); batch++) {
            // Each orphan is reconciled in its own transaction.
        }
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
        admission.shutdownNow();
        workers.shutdownNow();
    }
}
