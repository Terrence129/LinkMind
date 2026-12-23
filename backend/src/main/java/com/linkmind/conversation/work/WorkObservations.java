package com.linkmind.conversation.work;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.ObservationMapper.Watch;
import com.linkmind.conversation.work.ObservationSource.*;
import com.linkmind.finance.research.Research;
import com.linkmind.finance.research.ResearchAccess;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.linkmind.conversation.session.Session.digest;
import static com.linkmind.conversation.turn.TurnJournal.notFound;
import static com.linkmind.conversation.work.WorkView.workConflict;
import static com.linkmind.conversation.work.WorkView.workError;

@Service
class WorkObservations {
    record Overview(List<Target> targets, List<Active> active) {}
    record Active(UUID workId, long version, String state, UUID scopeGrantId, Long scopeGrantRev,
                  OffsetDateTime nextDue, String coverage, ObservationSpec spec, String latest) {}

    private final AccountAccess accounts;
    private final OriginMapper origins;
    private final TurnJournal journal;
    private final WorkMapper works;
    private final ObservationMapper db;
    private final Optional<ObservationSource> evidence;
    private final Optional<ResearchAccess> research;
    private final ObjectMapper json;

    WorkObservations(AccountAccess accounts, OriginMapper origins, TurnJournal journal,
                     WorkMapper works, ObservationMapper db, Optional<ObservationSource> evidence, Optional<ResearchAccess> research,
                     ObjectMapper json) {
        this.accounts = accounts;
        this.origins = origins;
        this.journal = journal;
        this.works = works;
        this.db = db;
        this.evidence = evidence;
        this.research = research;
        this.json = json;
    }

    private Map<String, Authorized> catalog(String owner, UUID origin, String model) {
        if (!origins.capabilities(owner, origin, null).orElseThrow(TurnJournal::notFound).delegate()) return Map.of();
        return evidence.map(source -> source.catalog(owner, origin, model)).orElse(List.of()).stream().collect(Collectors.toMap(
                a -> a.target().targetRef(), Function.identity(), (a,b) -> a, LinkedHashMap::new));
    }

    List<Target> targets(String owner, UUID origin, String provider) {
        if (provider == null || provider.isBlank()) return List.of();
        return catalog(owner, origin, provider).values().stream().map(Authorized::target).toList();
    }

    @Transactional(readOnly=true)
    public Overview list(String owner, UUID origin) {
        var allowed = catalog(owner, origin, null);
        return new Overview(allowed.values().stream().map(Authorized::target).toList(),
                db.active(owner, origin).stream().map(w -> active(owner, w, allowed)).flatMap(Optional::stream).toList());
    }

    private Optional<Active> active(String owner, Watch w, Map<String, Authorized> allowed) {
        var spec = spec(w);
        var scope = allowed.get(spec.targetRef());
        if (!current(owner, w, spec, scope)) return Optional.empty();
        String latest = w.latest() == null ? null : ObservationDelivery.summary(json.readTree(w.latest()));
        return Optional.of(new Active(w.workId(), w.version(), w.state(), w.grantId(), w.grantRev(),
                "WAITING".equals(w.state()) ? w.due() : null, scope.target().coverage(), spec, latest));
    }

    private ObservationSpec spec(Watch w) {
        return ObservationSpec.parse(json.readTree(w.scope()));
    }

    private boolean researchCurrent(String owner, UUID origin, ObservationSpec spec) {
        return spec.researchId() == null || research.filter(r -> r.active(owner, origin, new Research.Rev(spec.researchId(), spec.rev()))).isPresent();
    }

    private boolean current(String owner, Watch w, ObservationSpec spec, Authorized scope) {
        return scope != null && scope.accepts(w.rightsRef(), w.rightsVersion())
                && evidence.orElseThrow().retained(owner, w.workId())
                && (scope.target().expiresAt() == null || !scope.target().expiresAt().isBefore(spec.expiresAt().toInstant()))
                && researchCurrent(owner, w.origin(), spec);
    }

    private Authorized require(String owner, UUID origin, ObservationSpec spec, String model) {
        var scope = catalog(owner, origin, model).get(spec.targetRef());
        if (scope == null || !researchCurrent(owner, origin, spec)) throw notFound();
        if (scope.target().unit() == null && spec.operator() != ObservationSpec.Operator.CHANGE)
            throw workError("当前来源不支持数值阈值");
        if (scope.target().expiresAt() != null && scope.target().expiresAt().isBefore(spec.expiresAt().toInstant()))
            throw workError("观察期限超过来源授权");
        if (!spec.next(OffsetDateTime.now(), day -> true).isBefore(spec.expiresAt()))
            throw workError("观察到期前没有可执行的检查");
        return scope;
    }

    boolean available(String owner, UUID origin, JsonNode proposal, String provider) {
        if (provider == null || provider.isBlank()) return false;
        try {
            require(owner, origin, ObservationSpec.parse(proposal), provider);
            return true;
        } catch (org.springframework.web.server.ResponseStatusException invalid) {
            return false;
        }
    }

    // Explicit delegation has already locked, checked and persisted its Web origin and operation.
    void follow(String owner, UUID id, JsonNode proposal) {
        var item = works.find(id).filter(w -> w.ownerWeb() && w.scopeGrantId() == null).orElseThrow(TurnJournal::notFound);
        var spec = ObservationSpec.parse(proposal);
        bind(owner, id, spec, require(owner, item.originConversationId(), spec, item.provider()+"/"+item.model()));
    }

    private void bind(String owner, UUID id, ObservationSpec spec, Authorized scope) {
        var next = spec.next(OffsetDateTime.now(), day -> true);
        if (!next.isBefore(spec.expiresAt()) || db.follow(owner, id, json.writeValueAsString(spec), spec,
                scope.rightsRef(), scope.rightsVersion(), next) != 1) throw workConflict();
    }

    void resume(String owner, UUID id) {
        var watch = db.watch(owner,id).filter(w -> "PAUSED".equals(w.state())).orElseThrow(TurnJournal::notFound);
        var spec = spec(watch);
        if (!current(owner,watch,spec,require(owner,watch.origin(),spec,null))) throw notFound();
        if (db.resume(owner,id,spec.next(OffsetDateTime.now(),day -> true)) != 1) throw workConflict();
    }

    void stop(String owner, UUID id) {
        db.stop(owner, id);
    }

    @Transactional
    public Active confirm(String owner, UUID origin, WorkScopeController.Confirmation action) {
        if (action == null || action.operationId() == null || !"OBSERVE_PRIVATELY".equals(action.confirmation())
                || action.spec() == null || (action.workId() == null) != (action.version() == null))
            throw workError("请确认仅本人可见的只读观察范围");
        var spec = ObservationSpec.parse(action.spec());
        var main = origins.ensureMain(owner);
        if (!main.equals(origin)) journal.ownedConversation(owner, origin, true);
        String fingerprint = digest(json.writeValueAsString(Arrays.asList(origin, action.workId(), action.version(), spec)));
        var prior = db.prior(owner, action.operationId());
        if (prior.isPresent()) {
            if (!prior.get().fingerprint().equals(fingerprint)) throw workConflict();
            return receipt(owner, origin, prior.get().workId());
        }
        var scope = require(owner, origin, spec, null);
        UUID grant = UUID.randomUUID();
        long rev = 1;
        if (action.workId() != null) {
            var old = db.watch(owner, action.workId()).filter(w -> w.origin().equals(origin)).orElseThrow(TurnJournal::notFound);
            journal.lock(old.worker());
            if (old.version() != action.version() || !"WAITING".equals(old.state())) throw workConflict();
            if (old.grantId() != null) {
                grant = old.grantId();
                rev = old.grantRev() + 1;
            }
            close(owner, old);
        }
        db.grant(owner, grant, rev, origin, action.operationId(), fingerprint, json.writeValueAsString(spec), spec.expiresAt());
        UUID work = UUID.randomUUID(), worker = UUID.randomUUID(), turn = UUID.randomUUID();
        String title = "已授权的资料变化 · " + spec.time() + " " + spec.zone();
        works.createWorker(worker, main, title);
        db.receipt(worker, turn);
        if (db.create(owner, work, main, worker, turn, grant, rev, title) != 1) throw workConflict();
        bind(owner, work, spec, scope);
        return receipt(owner, origin, work);
    }

    private Active receipt(String owner, UUID origin, UUID work) {
        return db.watch(owner, work).filter(w -> w.origin().equals(origin))
                .flatMap(w -> active(owner, w, catalog(owner, origin, null))).orElseThrow(TurnJournal::notFound);
    }

    private void close(String owner, Watch w) {
        stop(owner, w.workId());
        var item = works.find(w.workId()).orElseThrow(TurnJournal::notFound);
        works.transition(item.id(), "WITHDRAWN", null, null, item.lastTurnId());
    }

    // No outbound work in this transaction. Serialize with pause/reset, then lock MAIN, origins and workers in order.
    @Transactional
    public void poll(String owner) {
        if (evidence.isEmpty() || db.mainDue(owner).isEmpty() || !accounts.active(owner)) return;
        origins.lock(owner);
        if (!origins.enabled(owner) || origins.lockMain(owner).isEmpty()) return;
        db.expire(owner);
        var due = db.due(owner);
        due.stream().map(Watch::origin).distinct().sorted().forEach(journal::lock);
        due.stream().map(Watch::worker).sorted().forEach(journal::lock);
        var delivery = new ObservationDelivery(owner, db, works, evidence.orElseThrow(), json);
        for (var entry : due.stream().collect(Collectors.groupingBy(Watch::origin)).entrySet()) {
            UUID origin = entry.getKey();
            if (!works.liveTurns(origin).isEmpty()) continue;
            var allowed = catalog(owner, origin, null);
            for (var w : entry.getValue()) {
                var spec = spec(w);
                var scope = allowed.get(spec.targetRef());
                if (!current(owner, w, spec, scope)) close(owner, w);
                else delivery.include(w, spec, scope);
            }
        }
        delivery.process((w, spec) -> current(owner, w, spec, catalog(owner, w.origin(), null).get(spec.targetRef())));
    }
}
