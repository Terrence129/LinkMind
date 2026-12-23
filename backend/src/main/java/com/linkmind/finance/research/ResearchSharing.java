package com.linkmind.finance.research;

import com.linkmind.Sha256;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.data.source.SourceRights;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

/** Separate from owner display. Never render a title, generated text, note, identifier or locator to a recipient. */
@Component
public record ResearchSharing(ChannelMapper channels, SourceRights rights, ObjectMapper json) {
    /** The reviewed policy names this exact route generation. No fallback to an owner or channel-wide grant. */
    public Optional<String> destination(String owner, UUID target) {
        if (target == null) return Optional.empty();
        var thread = channels.ownedThread(owner,target).filter(t -> t.available()
                && Set.of("direct","group").contains(t.kind())).orElse(null);
        if (thread == null) return Optional.empty();
        return channels.connection(owner,thread.connectionId()).filter(ChannelMapper.Connection::enabled)
                .filter(c -> channels.permissions(owner,c.id()).filter(p -> p.canInitiate()
                        && p.version()==c.version()).isPresent())
                .map(c -> thread.kind()+":"+Sha256.hex(json.writeValueAsString(List.of("research",target,c.id(),
                        c.version(),c.accountId(),thread.threadId(),thread.kind()))));
    }

    record Disclosure(String generation, Instant expires, List<Projection.Row> rows, List<String> labels) {
        Projection project(ResearchArchive.Page page, ResultLink link) {
            var data = new Projection.Dataset(List.of(column("metric","指标"),column("period","期间"),
                    column("scope","口径"),column("value","数值"),column("unit","单位")),rows);
            return new Projection(1,link,link.resultId(),page.edition().asOf().atOffset(ZoneOffset.UTC),
                    "按当时公开资料",false,labels,"公开财务记录",null,Map.of("facts",data),List.of(),List.of(),null);
        }

        private static Projection.Column column(String name, String label) {
            return new Projection.Column(name,"text",null,"text",label,null);
        }

        @Override public String toString() { return "Disclosure[restricted]"; }
    }

    Optional<Disclosure> authorize(String owner, UUID target, ResearchArchive.Page page, boolean delivery) {
        if (!page.current() || !page.head().saved() || !page.checked().unavailable().isEmpty()
                || page.checked().facts().values().stream().anyMatch(f -> f.time().privateImport()
                        || "owner".equals(f.evidence().sourceFamily()))) return Optional.empty();
        var destination = destination(owner,target).orElse(null);
        if (destination == null) return Optional.empty();
        var facts = page.claims().stream().filter(c -> c.kind()==Research.Kind.fact)
                .map(c -> page.checked().facts().get(c.evidence().getFirst().fact())).distinct().toList();
        if (facts.isEmpty() || facts.stream().map(f -> f.subject().issuerId()).distinct().count()!=1)
            return Optional.empty();
        var ids = facts.stream().map(Fact::rightsRef).distinct().sorted().toList();
        var policies = new HashMap<UUID,SourceRights.Policy>();
        var versions = new TreeMap<UUID,Long>();
        var expires = Instant.MAX;
        for (var grant : rights.db().currentBatch(owner,ids)) {
            var policy = rights.policy(grant);
            if (!policy.permits(Purpose.SHARE,destination) || delivery
                    && (!policy.permits(Purpose.RETAIN,destination) || !policy.permits(Purpose.RETAIN_RAW,destination)
                    || !policy.permits(Purpose.RETAIN_DIGEST,destination))) return Optional.empty();
            policies.put(grant.id(),policy);
            versions.put(grant.id(),grant.version());
            if (grant.expiresAt().isBefore(expires)) expires = grant.expiresAt();
        }
        var labels = new LinkedHashSet<String>();
        var rows = new ArrayList<Projection.Row>();
        for (var fact : facts) {
            var policy = policies.get(fact.rightsRef());
            if (policy == null || versions.get(fact.rightsRef())!=fact.rightsVersion()
                    || !policy.fields().contains(fact.metric()) || fact.value()==null
                    || !fact.time().visible(page.edition().asOf(),KnowledgeView.PUBLIC)
                    || !fact.quality().verified() || !fact.quality().flags().isEmpty() || !fact.dimensions().isEmpty()
                    || !fact.conversions().isEmpty() || !fact.checks().isEmpty() || !fact.conflicts().isEmpty())
                return Optional.empty();
            if (fact.expiresAt().isBefore(expires)) expires = fact.expiresAt();
            labels.add(policy.attribution());
            var period = fact.period();
            var span = (period.start()==null ? "" : period.start()+" 至 ")+period.end();
            var unit = "N/A".equals(fact.currency()) ? fact.unit() : fact.currency()+" "+fact.unit();
            rows.add(new Projection.Row("row"+rows.size(),Map.of("metric",fact.metric(),"period",span,
                    "scope",fact.scope()+" "+period.basis(),"value",fact.value(),"unit",unit),Map.of(),Map.of()));
        }
        var generation = Sha256.hex(json.writeValueAsString(List.of(destination,versions)));
        return Optional.of(new Disclosure(generation,expires,List.copyOf(rows),List.copyOf(labels)));
    }
}
