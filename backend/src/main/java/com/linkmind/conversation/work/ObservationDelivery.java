package com.linkmind.conversation.work;

import com.linkmind.conversation.work.ObservationCondition.Effect;
import com.linkmind.conversation.work.ObservationMapper.Watch;
import com.linkmind.conversation.work.ObservationSource.*;
import com.linkmind.finance.data.source.KnowledgeView;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;
import java.util.function.BiPredicate;

import static com.linkmind.conversation.session.Session.digest;
import static com.linkmind.conversation.work.WorkView.workConflict;

/** One wake-up. Source progress, effects, private receipt and all affected work inputs commit together. */
final class ObservationDelivery {
    private record Request(Watch watch, ObservationSpec spec, Authorized scope) {
        Instant after() {
            var start = watch.startedAt().toInstant();
            if (watch.watermark() == null) return start;
            var overlap = watch.watermark().minusHours(1).toInstant();
            return overlap.isBefore(start) ? start : overlap;
        }
    }
    private record Selection(UUID origin, Authorized scope) {}
    private record Delivery(UUID origin, UUID rights, long version, Instant slot, String event, String revision) {}
    private record Member(Request request, Effect effect) {}

    private final String owner;
    private final ObservationMapper db;
    private final WorkMapper works;
    private final ObservationSource source;
    private final ObjectMapper json;
    private final Map<Selection, List<Request>> reads = new LinkedHashMap<>();
    private final Map<Delivery, List<Member>> notifications = new LinkedHashMap<>();

    ObservationDelivery(String owner, ObservationMapper db, WorkMapper works, ObservationSource source, ObjectMapper json) {
        this.owner=owner;
        this.db=db;
        this.works=works;
        this.source=source;
        this.json=json;
    }

    void include(Watch watch, ObservationSpec spec, Authorized scope) {
        reads.computeIfAbsent(new Selection(watch.origin(), scope), ignored -> new ArrayList<>())
                .add(new Request(watch, spec, scope));
    }

    void process(BiPredicate<Watch, ObservationSpec> current) {
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        reads.forEach((target, requests) -> {
            var after = requests.stream().map(Request::after).min(Instant::compareTo).orElseThrow();
            var page = source.changes(owner, target.origin, target.scope, after, now.toInstant());
            for (var request : requests) check(request, page, now);
        });
        // Recheck once per affected scope, even if the page had multiple changes.
        notifications.values().stream().flatMap(List::stream).map(Member::request).distinct().forEach(request -> {
            var research = request.spec.researchId();
            if (research != null && db.holdResearch(owner,research).isEmpty()) throw workConflict();
            db.holdSources(owner,request.watch.workId());
            if (!current.test(request.watch, request.spec)) throw workConflict();
        });
        notifications.forEach(this::publish);
    }

    private void check(Request request, Page page, OffsetDateTime now) {
        var w = request.watch;
        var condition = "{}".equals(w.condition()) ? ObservationCondition.EMPTY
                : json.readValue(w.condition(), ObservationCondition.class);
        long transition = w.transition();
        boolean gap = !page.complete() || !request.scope.history() && w.due().plusMinutes(2).isBefore(now);
        boolean previousGap = w.gap();
        for (var change : page.changes()) {
            var fact = change.fact();
            var known = fact.time().knownAt(KnowledgeView.SYSTEM);
            if (known.isEmpty() || known.get().isAfter(now.toInstant()) || !fact.expiresAt().isAfter(now.toInstant())
                    || !request.scope.accepts(fact.rightsRef(), fact.rightsVersion())) {
                gap = true;
                continue;
            }
            if (known.get().isBefore(request.after())) continue;
            var result = condition.apply(request.spec, fact, change.correction());
            var effect = result.effect();
            var detail = json.createObjectNode().put("effect", effect.name()).put("period", fact.period().end().toString());
            detail.set("ref", json.valueToTree(fact.ref()));
            boolean notify = effect != Effect.QUIET && (effect != Effect.GAP || !previousGap);
            if (db.register(owner,w.workId(),change.logicalEvent(),change.revision(),transition+(notify ? 1 : 0),
                    json.writeValueAsString(detail)) == 0) continue;
            condition = result.condition();
            if (effect == Effect.GAP) gap = previousGap = true;
            if (notify) transition++;
            record(request, change.logicalEvent(), change.revision(), transition, effect, notify);
        }
        if (gap && !previousGap) {
            var revision = w.due().toInstant().toString();
            if (db.register(owner,w.workId(),"coverage",revision,transition+1,"{\"effect\":\"GAP\"}") == 1)
                record(request,"coverage",revision,++transition,Effect.GAP,true);
        }
        var next = request.spec.next(now, day -> true);
        var watermark = page.complete() && !gap ? now : w.watermark();
        if (db.advance(owner,w.workId(),watermark,next,json.writeValueAsString(condition),transition,gap)!=1)
            throw workConflict();
    }

    private void record(Request request, String event, String revision, long transition, Effect effect, boolean notify) {
        var w = request.watch;
        String source = digest(json.writeValueAsString(List.of(event, revision, transition)));
        if (db.input(owner,w.workId(),source,effect.name()) != 1) throw workConflict();
        if (notify) {
            var key = new Delivery(w.origin(),w.rightsRef(),w.rightsVersion(),w.due().toInstant(),event,revision);
            notifications.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Member(request, effect));
        }
    }

    private void publish(Delivery key, List<Member> members) {
        var proposed = UUID.randomUUID();
        var receipt = db.delivery(owner, key.origin, digest(json.writeValueAsString(key)), proposed);
        for (var member : members) {
            var work = member.request.watch.workId();
            if (db.link(owner, work, key.event, key.revision, receipt)!=1) throw workConflict();
        }
        if (!receipt.equals(proposed)) return;
        UUID primary = members.getFirst().request.watch.workId();
        var item = works.find(primary).orElseThrow();
        // Do not copy licensed fields, labels, amounts or claim text into a generic work receipt.
        String text = members.stream().allMatch(m -> m.effect==Effect.GAP)
                ? "这次检查未能确认完整覆盖，请在原对话查看缺口。"
                : "发现与 " + members.size() + " 项关注有关的变化。请在原对话核对来源、影响和下一次检查。";
        works.touch(primary);
        works.publish(receipt, primary, item.version()+1, "RESULT", text);
    }

    static String summary(JsonNode detail) {
        String period = detail.has("period") ? detail.path("period").asString() + " · " : "";
        return period + switch (Effect.valueOf(detail.path("effect").asString())) {
            case CANDIDATE -> "收到新的待核实材料，暂不据此判断";
            case CHANGED -> "新资料有变化，对原判断的影响待核实";
            case CROSSED -> "已达到设定条件，请核对原判断";
            case CORRECTED -> "订正改变了原有依据，请重新核对";
            case GAP -> "资料或覆盖时间不完整，无法确认期间变化";
            case QUIET -> throw new IllegalStateException("Quiet event has no delivery");
        };
    }
}
