package com.linkmind.agent;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.conversation.ConversationStore;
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
    private final Map<UUID, Work> active = new ConcurrentHashMap<>();
    private final UUID worker = UUID.randomUUID();
    private final boolean cleanup;
    private final UUID cleanupScope;
    private final Semaphore slots = new Semaphore(8);
    private final ConversationSchema schema;
    private final ConversationStore store;
    private final ModelClient model;
    private final ConversationExecutor loop;
    private final Set<String> owners;

    public ConversationScheduler(ConversationSchema schema, ConversationStore store, ModelClient model,
                                ConversationExecutor loop, LocalAccess access,
                                @Value("${linkmind.events.cleanup}") boolean cleanup,
                                @Value("${linkmind.events.cleanup-scope}") String cleanupScope) {
        this.loop = loop;
        this.cleanup = cleanup;
        this.cleanupScope = cleanupScope.isBlank() ? null : UUID.fromString(cleanupScope);
        this.schema = schema;
        this.store = store;
        this.model = model;
        this.owners = access.owners();
    }

    @Scheduled(fixedDelay = 150)
    void poll() {
        if (owners.isEmpty() || !schema.isReady()) {
            return;
        }
        while (slots.tryAcquire()) {
            Optional<Work> job;
            try {
                // Keep the final execution slot available for foreground chat.
                job = store.claim(owners, worker, slots.availablePermits() > 0);
            } catch (RuntimeException failure) {
                slots.release();
                log.debug("Conversation queue temporarily unavailable ({})", failure.getClass().getSimpleName());
                return;
            }
            if (job.isEmpty()) {
                slots.release();
                return;
            }
            Work work = job.get();
            model.begin(work.turnId());
            active.put(work.turnId(), work);
            workers.execute(() -> {
                try {
                    loop.run(work, workers);
                } catch (RuntimeException failure) {
                    log.error("Could not persist execution for turn {} ({})", work.turnId(), failure.getClass().getSimpleName());
                    try {
                        store.fail(work, "EXECUTION_ERROR");
                    } catch (RuntimeException unavailable) {
                        log.error("Could not save terminal state for turn {} ({})", work.turnId(), unavailable.getClass().getSimpleName());
                    }
                } finally {
                    active.remove(work.turnId());
                    model.end(work.turnId());
                    try {
                        store.release(work, worker);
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
        for (Work work : active.values()) {
            if (!store.renew(work, worker)) model.cancel(work.turnId());
            else model.steer(work.turnId(), store.steerThrough(work.turnId()));
        }
        for (int batch = 0; batch < 10 && store.interruptOrphan(owners); batch++) {
            // Each orphan is reconciled in its own transaction.
        }
    }

    @Scheduled(fixedDelayString = "${linkmind.events.cleanup-interval-ms}")
    void maintainEvents() {
        if (!schema.isReady()) return;
        store.initializeRetention();
        if (cleanup) {
            for (int batch = 0; batch < 10 && store.pruneEvents(cleanupScope) != 0; batch++) {
                // Each batch advances the replay watermark in the same transaction as its delete.
            }
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
