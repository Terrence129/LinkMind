package com.linkmind.agent;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.turn.TurnQueue;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelClient;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Component
public class ConversationScheduler {
    private static final Logger log = LoggerFactory.getLogger(ConversationScheduler.class);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<UUID, Turn> active = new ConcurrentHashMap<>();
    private final UUID worker = UUID.randomUUID();
    private final boolean cleanup;
    private final UUID cleanupScope;
    private final Semaphore slots = new Semaphore(8);
    private final ConversationSchema schema;
    private final TurnJournal journal;
    private final TurnQueue queue;
    private final ModelClient model;
    private final ConversationExecutor loop;
    private final Set<String> owners;

    public ConversationScheduler(ConversationSchema schema, TurnJournal journal, TurnQueue queue, ModelClient model,
                                ConversationExecutor loop, LocalAccess access,
                                @Value("${linkmind.events.cleanup}") boolean cleanup,
                                @Value("${linkmind.events.cleanup-scope}") String cleanupScope) {
        this.loop = loop;
        this.cleanup = cleanup;
        this.cleanupScope = cleanupScope.isBlank() ? null : UUID.fromString(cleanupScope);
        this.schema = schema;
        this.journal = journal;
        this.queue = queue;
        this.model = model;
        this.owners = access.owners();
    }

    @Scheduled(fixedDelay = 150)
    void poll() {
        if (owners.isEmpty() || !schema.isReady()) {
            return;
        }
        while (slots.tryAcquire()) {
            Optional<Turn> job;
            try {
                // Keep the final execution slot available for foreground chat.
                job = queue.claim(owners, worker, slots.availablePermits() > 0);
            } catch (RuntimeException failure) {
                slots.release();
                log.debug("Session queue temporarily unavailable ({})", failure.getClass().getSimpleName());
                return;
            }
            if (job.isEmpty()) {
                slots.release();
                return;
            }
            Turn turn = job.get();
            model.begin(turn.turnId());
            active.put(turn.turnId(), turn);
            workers.execute(() -> {
                try {
                    loop.run(turn, workers);
                } catch (RuntimeException failure) {
                    log.error("Could not persist execution for turn {} ({})", turn.turnId(), failure.getClass().getSimpleName());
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
                        slots.release();
                    }
                }
            });
        }
    }

    @Scheduled(fixedDelay = 350)
    void maintainWorkers() {
        if (owners.isEmpty() || !schema.isReady()) return;
        for (Turn turn : active.values()) {
            if (!queue.renew(turn, worker)) model.cancel(turn.turnId());
            else model.steer(turn.turnId(), journal.steerThrough(turn.turnId()));
        }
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
        workers.shutdownNow();
    }
}
