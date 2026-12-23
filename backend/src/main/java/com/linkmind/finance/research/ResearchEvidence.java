package com.linkmind.finance.research;

import com.linkmind.finance.calculation.CalcResult;
import com.linkmind.finance.calculation.Calculations;
import com.linkmind.finance.calculation.VerifiedFacts;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.Quality;
import com.linkmind.finance.data.source.Access;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.data.source.SourceRights;
import com.linkmind.finance.research.Research.Kind;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static com.linkmind.finance.research.Claim.check;

@Component
record ResearchEvidence(ResearchMapper db, SourceRights rights, ObjectMapper json) {
    record Checked(Map<FactRef, Fact> facts, Map<UUID, CalcResult.Node> nodes,
                   Set<UUID> unavailable, List<ResearchMapper.Leaf> dependencies, Set<UUID> calculable) {
        @Override public String toString() { return "Checked[restricted]"; }
    }

    Checked inspect(String owner, List<Claim> claims, Instant asOf, KnowledgeView view,
                    Purpose purpose, UUID originMessage, Set<UUID> selectedDocuments, Research.Rev previous) {
        var refs = new LinkedHashSet<FactRef>();
        for (var claim : claims) for (var item : claim.evidence()) if (item.fact() != null) refs.add(item.fact());
        check(refs.size() <= 128);
        var facts = new HashMap<FactRef, Fact>();
        var grants = new LinkedHashSet<UUID>();
        if (!refs.isEmpty()) {
            for (var row : db.facts(owner, json.writeValueAsString(refs), asOf, view.wire(), purpose.name(),
                    Access.OWNER_WEB, originMessage, json.writeValueAsString(selectedDocuments), previous == null ? null : previous.researchId(),
                    previous == null ? 0 : previous.rev())) {
                Fact f = json.readValue(row, Fact.class);
                if (!f.quality().verified() && !ownerStatement(f) || f.quality().flags().contains(Quality.Flag.PARTIAL)
                        || !f.conflicts().isEmpty() || !f.time().visible(asOf, view)
                        || f.period().observedAt() != null && f.period().observedAt().isAfter(asOf)
                        || f.period().effectiveAt() != null && f.period().effectiveAt().isAfter(asOf)) continue;
                grants.add(f.rightsRef());
                facts.put(f.ref(), f);
            }
        }
        var computable = new HashSet<UUID>();
        if (!grants.isEmpty()) {
            for (var grant : rights.db().currentBatch(owner, grants))
                if (rights.policy(grant).permits(Purpose.CALCULATE, Access.OWNER_WEB)) computable.add(grant.id());
        }
        var unavailable = new LinkedHashSet<UUID>();
        if (previous != null && originMessage == null) unavailable.addAll(db.withdrawn(owner, previous));
        for (var claim : claims) {
            var quote = claim.quotation();
            if (quote != null && db.original(owner, quote.messageId(), quote.revision()).filter(claim.text()::equals).isEmpty())
                unavailable.add(claim.id());
        }
        return verify(claims, facts, computable, unavailable);
    }

    private static boolean ownerStatement(Fact fact) {
        return fact.time().privateImport() && "owner".equals(fact.evidence().sourceFamily())
                && fact.quality().presence() == Quality.Presence.AVAILABLE
                && fact.quality().flags().equals(Set.of(Quality.Flag.UNVERIFIED))
                && "supplied_table".equals(fact.quality().reason());
    }

    static Checked verify(List<Claim> claims, Map<FactRef, Fact> facts, Set<UUID> computable, Set<UUID> withdrawn) {
        var nodes = new LinkedHashMap<UUID, CalcResult.Node>();
        var indexed = new ArrayList<ResearchMapper.Leaf>();
        var denied = new LinkedHashSet<>(withdrawn);
        for (var claim : claims) {
            var inputs = new LinkedHashMap<FactRef, Fact>();
            int i = 0;
            for (var item : claim.evidence()) {
                var fact = item.fact() == null ? null : facts.get(item.fact());
                if (item.fact() != null && fact == null) {
                    denied.add(claim.id());
                    continue;
                }
                if (fact != null) {
                    if (claim.kind() == Kind.statement) {
                        boolean supplied = ownerStatement(fact);
                        if (supplied != (claim.state() == Research.State.insufficient) || !supplied && fact.text() == null)
                            denied.add(claim.id());
                    } else if (!fact.quality().verified()) denied.add(claim.id());
                    if (claim.formula() != null && !computable.contains(fact.rightsRef())) denied.add(claim.id());
                    inputs.put(fact.ref(), fact);
                }
                indexed.add(new ResearchMapper.Leaf(claim.id(), i++, item.role().name(), item.fact(),
                        fact == null ? null : fact.rightsRef(), fact == null ? null : fact.rightsVersion(),
                        item.claim(), claim.formula() == null ? null : claim.formula().nodeId()));
            }
            if (claim.formula() == null || denied.contains(claim.id())) continue;
            try {
                var formula = claim.formula();
                var result = Calculations.evaluate(formula.input(), VerifiedFacts.of(inputs.values()));
                var found = result.nodes().stream().filter(n -> n.nodeId().equals(formula.nodeId())
                        && n.source() == null && n.value() != null && n.quality().verified()
                        && !n.quality().flags().contains(Quality.Flag.PARTIAL)).findFirst();
                found.ifPresentOrElse(n -> nodes.put(claim.id(), n), () -> denied.add(claim.id()));
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                denied.add(claim.id());
            }
        }
        return new Checked(Map.copyOf(facts), Map.copyOf(nodes), Set.copyOf(Claim.affected(claims, denied)), List.copyOf(indexed),Set.copyOf(computable));
    }
}
