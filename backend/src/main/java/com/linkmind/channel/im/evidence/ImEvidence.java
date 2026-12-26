package com.linkmind.channel.im.evidence;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.im.ImService;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.social.CollaborationSources;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One deliberately selected text passage. Read, respond, save and cross-account linking are separate grants. */
@RestController
@RequestMapping("/api/im")
record ImEvidence(AccountAccess accounts, ImService im, ImEvidenceMapper db, MemoryService memory,
                  CollaborationSources sources, ObjectMapper json, TransactionTemplate tx) {
    record Selection(Boolean enabled) {}

    @GetMapping("/rooms/{room}/memory")
    List<UUID> selected(HttpServletRequest request, @PathVariable UUID room) {
        return db.selected(accounts.requireWorkspace(request), room);
    }

    @PutMapping("/messages/{message}/memory")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void select(HttpServletRequest request, @PathVariable UUID message, @RequestBody Selection input) {
        String owner = accounts.requireWorkspace(request);
        if (input.enabled() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        String room = im.message(owner, message.toString()).roomId();
        tx.executeWithoutResult(status -> {
            if (input.enabled()) im.lockRoom(owner, room);
            else im.lockHistory(owner, room);
            memory.lockVersion(owner);
            if (!input.enabled()) {
                UUID feed = db.feed(owner, message);
                if (feed != null) sources.revoke(owner, feed);
            } else {
                UUID feed = db.enable(owner, message);
                if (feed == null) throw unavailable();
                var original = im.message(owner, message.toString());
                var event = new CollaborationSources.Event(message.toString(), "human/" + original.owner(),
                        original.sender().name(), original.createdAt().atOffset(ZoneOffset.UTC), original.text(), null);
                String context = json.writeValueAsString(Map.of("ordinary", true, "owner", owner.equals(original.owner()),
                        "assistant", false, "server", message.toString(), "name", event.name(), "mentions", Map.of()));
                var saved = sources.snapshot(owner, feed, event, context);
                if (!db.visible(owner, saved.sourceId())) throw unavailable();
            }
            db.changed(owner);
        });
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "仅能选择当前可见且未遗忘的本人或他人原创文字");
    }
}
