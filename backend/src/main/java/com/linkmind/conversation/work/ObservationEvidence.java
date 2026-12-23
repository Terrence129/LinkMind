package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.source.Access;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static com.linkmind.conversation.session.Session.digest;

/** An observation checks local, licensed system-time evidence. It never claims a real-time market subscription. */
@Component
record ObservationEvidence(ObservationEvidenceMapper db, ObjectMapper json) implements ObservationSource {
    @Override
    public List<Authorized> catalog(String owner, UUID origin, String provider) {
        var rows = db.catalog(owner, origin, provider, Instant.now());
        if (rows.size()>4096) throw WorkView.workError("可用范围过多，请先缩小来源授权");
        var grouped = new LinkedHashMap<String, List<ObservationEvidenceMapper.Candidate>>();
        rows.forEach(c -> grouped.computeIfAbsent(c.ref(), key -> new ArrayList<>()).add(c));
        return grouped.values().stream().map(series -> {
            var first = series.getFirst();
            boolean local = "LOCAL".equals(first.protocol());
            String name = first.label()==null ? first.market() + " · " + first.ref().substring(0,8) : first.label();
            String source = local && "owner".equals(first.family()) ? "本人提供" : first.family();
            String label = String.join(" · ",name,source,first.metric(),first.scope(),first.basis());
            String coverage = local ? "仅检查后续获准导入的资料" : "仅核对本机新收到的获准资料，不覆盖上游未收录的变化";
            var target = new Target(first.ref(),label,first.unit(),coverage,first.expires());
            var grants = new HashSet<Grant>();
            series.forEach(c -> grants.add(new Grant(c.rights(),c.version())));
            return new Authorized(target,first.rights(),first.version(),true,Set.copyOf(grants));
        }).toList();
    }

    @Override public boolean retained(String owner, UUID work) { return db.retained(owner,work); }

    @Override
    public Page changes(String owner, UUID origin, Authorized selection, Instant after, Instant through) {
        var events = new ArrayList<Change>();
        for (int offset=0;offset<4096;offset+=512) {
            var rows = db.changes(owner,origin,selection.target().targetRef(),after,through,
                    "system", Access.Purpose.OBSERVE.name(), Access.OWNER_WEB,offset);
            for (int i=0;i<Math.min(rows.size(),512);i++) {
                var fact = json.readValue(rows.get(i), Fact.class);
                if (!selection.accepts(fact.rightsRef(),fact.rightsVersion())) return new Page(events,false);
                var provenance = fact.evidence();
                var period = fact.period();
                String event = digest(json.writeValueAsString(Arrays.asList(fact.subject().issuerId(),
                        provenance.sourceFamily(),provenance.externalDocId(),period.start(),period.end(),period.basis())));
                String rev = digest(json.writeValueAsString(List.of(provenance.sourceVersion(),fact.ref().rev())));
                events.add(new Change(event,rev,fact.ref().rev()>1,fact));
            }
            if (rows.size()<=512) return new Page(events,true);
        }
        return new Page(events,false);
    }
}
