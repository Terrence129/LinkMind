package com.linkmind.channel.im.ingress;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelCatalog;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
record DirectedRequests(AccountAccess accounts, DirectedMapper db, ConversationSchema schema,
                        ModelCatalog models, RuntimeSettings runtime, SessionService sessions, TransactionTemplate tx) {
    @GetMapping("/api/im/rooms/{room}/addresses")
    List<DirectedMapper.Status> statuses(HttpServletRequest request, @PathVariable UUID room) {
        return db.statuses(UUID.fromString(accounts.requireWorkspace(request)), room);
    }

    @Scheduled(fixedDelay = 1000)
    void drain() {
        if (!schema.isReady()) return;
        db.settle();
        for (int i = 0; i < 16; i++) {
            var request = tx.execute(status -> {
                var next = db.take();
                if (next == null) return null;
                if (!db.active(next.messageId())) {
                    db.admit(next.messageId(), "CANCELED", null);
                    return next;
                }
                var available = runtime.models(next.owner(), models.availableModels());
                if (available.isEmpty()) {
                    db.admit(next.messageId(), "UNAVAILABLE", null);
                    return next;
                }
                var model = available.getFirst();
                var choice = new ModelCatalog.Choice(model.provider(), model.model());
                // Each audience gets an isolated EXTERNAL input reference, never an owner chat or copied room log.
                String effort = model.preferredEffort() != null ? model.preferredEffort() : model.defaultEffort();
                try {
                    runtime.snapshot(next.owner(), choice, models.settings(choice, effort));
                } catch (ResponseStatusException invalidBudgetOrRoute) {
                    db.admit(next.messageId(), "UNAVAILABLE", null);
                    return next;
                }
                UUID id = UUID.randomUUID();
                db.create(id, next.owner());
                var input = new Session.Input(id, "EXTERNAL", next.owner(), choice, "LinkMind 定向消息", next.messageId());
                var receipt = sessions.deliver(input, effort, Turn.WebSearch.OFF);
                if (db.admit(next.messageId(), "RUNNING", receipt.turnId()) != 1) throw new IllegalStateException();
                return next;
            });
            if (request == null) break;
        }
    }
}
