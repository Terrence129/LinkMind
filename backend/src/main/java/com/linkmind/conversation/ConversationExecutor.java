package com.linkmind.conversation;

import com.linkmind.conversation.ConversationStore.Step;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelFailure;
import com.linkmind.model.TextModel;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Component
public class ConversationExecutor {
    private static final Logger log = LoggerFactory.getLogger(ConversationExecutor.class);
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(8);
    private final ConversationSchema schema;
    private final ConversationStore store;
    private final TextModel model;
    private final Set<String> owners;

    public ConversationExecutor(ConversationSchema schema, ConversationStore store, TextModel model, LocalAccess access) {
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
                job = store.claim(owners);
            } catch (RuntimeException failure) {
                slots.release();
                log.debug("Conversation queue temporarily unavailable ({})", failure.getClass().getSimpleName());
                return;
            }
            if (job.isEmpty()) {
                slots.release();
                return;
            }
            workers.execute(() -> {
                Work work = job.get();
                try {
                    run(work);
                } catch (RuntimeException failure) {
                    log.error("Could not persist execution for turn {} ({})", work.turnId(), failure.getClass().getSimpleName());
                } finally {
                    slots.release();
                }
            });
        }
    }

    private void run(Work work) {
        boolean followUp;
        do {
            Optional<Step> next = store.prepare(work);
            if (next.isEmpty()) {
                return;
            }
            Step step = next.get();
            var inputs = step.context().stream().map(message -> new TextModel.Input(message.role(), message.text())).toList();
            TextModel.Result result;
            try {
                result = model.generate(work.choice(), work.settings(), inputs,
                        () -> store.accepted(work, step), text -> store.delta(work, step, text));
            } catch (ModelFailure failure) {
                result = new TextModel.Result(failure.getMessage(), null);
            } catch (RuntimeException failure) {
                log.error("Model execution failed for turn {} ({})", work.turnId(), failure.getClass().getSimpleName());
                result = new TextModel.Result("EXECUTION_ERROR", null);
            }
            followUp = store.finish(work, step, result.reason(), result.usage());
        } while (followUp);
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
