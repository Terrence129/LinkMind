package com.linkmind.finance.research;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.research.Research.*;
import com.linkmind.finance.research.ResearchMapper.Edition;
import com.linkmind.finance.research.ResearchMapper.Head;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static com.linkmind.finance.research.Claim.check;

/** The archive owns versions, not session permissions, scheduled work or portfolio state. */
@Service
final class ResearchArchive implements ResearchAccess {
    record Edit(UUID researchId, int expectedHead, String subject, Instant asOf, KnowledgeView view,
                ResearchMethod method, String change, List<Claim> claims, Set<UUID> selectedDocuments) {
        Edit(UUID researchId, int expectedHead, String subject, Instant asOf, KnowledgeView view,
             ResearchMethod method, String change, List<Claim> claims) {
            this(researchId,expectedHead,subject,asOf,view,method,change,claims,Set.of());
        }

        Edit {
            selectedDocuments = Set.copyOf(selectedDocuments);
            check((researchId == null) == (expectedHead == 0) && expectedHead >= 0);
            check(Claim.valid(subject, 160) && Claim.valid(change, 512));
            check(asOf != null && !asOf.isAfter(Instant.now()) && view != null && method != null);
            claims = Claim.validate(claims);
        }
        @Override public String toString() { return "Edit[restricted]"; }
    }

    record Page(Head head, Edition edition, List<Claim> claims, ResearchEvidence.Checked checked) {
        Rev revision() { return new Rev(edition.researchId(), edition.rev()); }
        boolean current() { return head.headRev() == edition.rev(); }
        List<Claim> visible() {
            return claims.stream().filter(c -> !checked.unavailable().contains(c.id())).toList();
        }
        List<UUID> ids() { return visible().stream().map(Claim::id).toList(); }
        @Override public String toString() { return "Page[restricted]"; }
    }

    private final ResearchMapper db;
    private final OriginMapper origins;
    private final ResearchEvidence evidence;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final ConversationSchema schema;

    ResearchArchive(ResearchMapper db, OriginMapper origins, ResearchEvidence evidence,
                    ObjectMapper json, TransactionTemplate tx, ConversationSchema schema) {
        this.db = db;
        this.origins = origins;
        this.evidence = evidence;
        this.json = json;
        this.tx = tx;
        this.schema = schema;
    }

    Origin origin(Turn turn, UUID operation) {
        return origins.web(turn.owner(),turn.conversationId(),turn.turnId(),operation)
                .orElseThrow(ResearchArchive::unavailable);
    }

    private static IllegalArgumentException unavailable() {
        return new IllegalArgumentException("RESEARCH_UNAVAILABLE");
    }

    private List<Claim> claims(Edition row) {
        return Claim.validate(Arrays.asList(json.readValue(row.claims(), Claim[].class)));
    }

    Optional<Page> page(String owner, UUID id, Integer revision, Instant at, Purpose purpose) {
        return db.head(owner, id).flatMap(head -> db.edition(owner, id, revision, at)
                .filter(row -> row.rev() <= head.headRev()).map(row -> {
                    var claims = claims(row);
                    var checked = evidence.inspect(owner, claims, row.asOf(),
                            KnowledgeView.valueOf(row.view().toUpperCase(Locale.ROOT)), purpose, null, Set.of(), new Rev(id, row.rev()));
                    return new Page(head, row, claims, checked);
                }));
    }

    Optional<Page> open(Origin origin, UUID id, Integer revision, Instant at) {
        var head = db.head(origin.owner(), id);
        if (head.isEmpty()) return Optional.empty();
        // Other conversations need a deliberate owner selection. A model-supplied UUID alone is insufficient.
        if (!head.get().conversation().equals(origin.conversationId())) {
            if (!head.get().saved()) return Optional.empty();
            var selection = db.original(origin.owner(), origin.messageId(), origin.messageRevision());
            if (selection.isEmpty() || !selection.get().contains(id.toString())) return Optional.empty();
        }
        return page(origin.owner(), id, revision, at, Purpose.DISPLAY)
                .filter(p -> !p.visible().isEmpty() || p.head().conversation().equals(origin.conversationId()));
    }

    @Override public boolean active(String owner, UUID originConversation, Rev revision) {
        if (owner == null || originConversation == null || revision == null) return false;
        return page(owner, revision.researchId(), revision.rev(), null, Purpose.OBSERVE)
                .filter(p -> p.head().conversation().equals(originConversation) && p.head().saved()
                        && p.checked().unavailable().isEmpty()).isPresent();
    }

    /** A proposal has no durable effect. Finalization rechecks the same input under the owner and turn locks. */
    Change preview(Turn turn, UUID operation, Edit edit) {
        return apply(turn, operation, edit, false);
    }

    Change append(Turn turn, UUID operation, Edit edit) {
        return tx.execute(status -> {
            origins.lock(turn.owner());
            return apply(turn, operation, edit, true);
        });
    }

    private Change apply(Turn turn, UUID operation, Edit edit, boolean commit) {
        Origin origin = origin(turn, operation);
        String owner = origin.owner();
        var replay = db.written(owner, operation);
        if (replay.isPresent()) {
            var r = replay.get();
            var page = open(origin, r.researchId(), r.rev(), null).orElseThrow(ResearchArchive::unavailable);
            check(page.checked().unavailable().isEmpty() && (edit.researchId() == null || edit.researchId().equals(r.researchId()))
                    && edit.expectedHead() + 1 == r.rev() && edit.claims().equals(page.claims())
                    && edit.change().equals(r.change()) && edit.subject().equals(page.head().subject())
                    && edit.method().name().equals(r.method()) && edit.view().wire().equals(r.view())
                    && edit.asOf().truncatedTo(java.time.temporal.ChronoUnit.MICROS).equals(r.asOf()));
            return new Change(r.researchId(), r.rev(), page.head().saved() ? "saved" : "draft",
                    List.of(json.readValue(r.changed(), UUID[].class)));
        }
        Head old = null;
        var prior = List.<Claim>of();
        UUID id = edit.researchId();
        if (id != null) {
            old = db.head(owner,id).filter(h -> h.conversation().equals(origin.conversationId()))
                    .orElseThrow(ResearchArchive::unavailable);
            if (old.headRev() != edit.expectedHead()) return conflict(owner, id, edit.expectedHead());
            check(old.subject().equals(edit.subject()));
            prior = claims(db.edition(owner, id, old.headRev(), null).orElseThrow(ResearchArchive::unavailable));
        } else id = UUID.randomUUID();
        for (var claim : edit.claims()) {
            if (claim.author() != Author.user || prior.contains(claim)) continue;
            check(claim.kind() == Kind.hypothesis && claim.quotation().messageId().equals(origin.messageId())
                    && claim.quotation().revision().equals(origin.messageRevision())
                    && db.original(owner, origin.messageId(), origin.messageRevision()).filter(claim.text()::equals).isPresent());
        }
        var changes = Claim.changes(prior, edit.claims());
        check(!changes.isEmpty());
        var verified = evidence.inspect(owner, edit.claims(), edit.asOf(), edit.view(), Purpose.DISPLAY,
                origin.messageId(), edit.selectedDocuments(), old == null ? null : new Rev(id, old.headRev()));
        if (!verified.unavailable().isEmpty()) throw unavailable();
        String body = json.writeValueAsString(edit.claims());
        check(body.length() <= 64_000);
        var rev = new Rev(id, edit.expectedHead() + 1);
        var change = new Change(id,rev.rev(),old != null && old.saved() ? "saved" : "draft", changes);
        if (!commit) return change;
        if (old == null) db.create(origin, id, edit.subject(), Instant.now().plus(Duration.ofHours(24)));
        else if (db.advance(origin,id,edit.expectedHead()) != 1) return conflict(owner,id,edit.expectedHead());
        var method = edit.method().entry();
        db.append(origin, new Edition(id, rev.rev(), origin.messageId(), origin.messageRevision(), "assistant",
                edit.asOf().truncatedTo(java.time.temporal.ChronoUnit.MICROS), edit.view().wire(), method.id(),
                method.version(), turn.choice().provider(), turn.choice().model(), edit.change(), body,
                json.writeValueAsString(changes), null));
        db.index(owner, rev, verified.dependencies());
        return change;
    }

    private Change conflict(String owner, UUID id, int after) {
        var head = db.head(owner,id).orElseThrow(ResearchArchive::unavailable);
        return new Change(id, head.headRev(), "conflict", db.differences(owner, id, after));
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    public void purgeExpired() {
        if (schema.isReady()) db.purgeExpired();
    }

    boolean command(String owner, UUID conversation, Rev revision, String kind) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            origins.lock(owner);
            if ("save".equals(kind)) db.lockGrants(owner,revision);
            var page = page(owner, revision.researchId(), revision.rev(), null, Purpose.DISPLAY)
                    .filter(p -> p.current() && p.head().conversation().equals(conversation));
            if (page.isEmpty()) return false;
            return switch (kind) {
                case "save" -> page.get().checked().unavailable().isEmpty() &&
                        db.confirm(owner,conversation,revision,origins.generation(owner)) == 1;
                case "deleteResearch" -> {
                    if (db.delete(owner,conversation,revision) != 1) yield false;
                    db.removeResults(owner,revision.researchId());
                    yield true;
                }
                default -> false;
            };
        }));
    }
}
