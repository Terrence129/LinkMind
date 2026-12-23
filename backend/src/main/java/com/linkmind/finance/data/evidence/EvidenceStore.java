package com.linkmind.finance.data.evidence;

import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;

/** Immutable, owner-qualified source versions. A caller must also verify its message, input or archive binding. */
@Component
public record EvidenceStore(EvidenceMapper db, SourceRights rights, ObjectMapper json, TransactionTemplate tx) {
    public enum Event { SUPPLEMENT, SUPERSEDE, WITHDRAW }

    private EvidenceMapper.Times times(InformationTime t) {
        return new EvidenceMapper.Times(json.writeValueAsString(t), t.knownAt(KnowledgeView.PUBLIC).orElse(null),
                t.knownAt(KnowledgeView.PROVIDER).orElse(null), t.knownAt(KnowledgeView.SYSTEM).orElse(null));
    }

    /** Insert one validated extraction atomically. A retry cannot replace an earlier extraction. */
    public boolean record(String owner, List<Fact> facts) {
        return record(owner,facts,Set.of());
    }

    private boolean record(String owner,List<Fact> facts,Set<UUID> dependencies) {
        if (facts.isEmpty() || facts.size()>4096) throw new IllegalArgumentException("document_size");
        var first = facts.getFirst();
        return Boolean.TRUE.equals(tx.execute(status -> {
            var grant = rights.db().current(owner,first.rightsRef()).orElseThrow(EvidenceStore::denied);
            var policy = rights.policy(grant);
            if (!policy.permits(Purpose.READ,OWNER_WEB) || !policy.permits(Purpose.RETAIN,OWNER_WEB)
                    || !policy.permits(Purpose.RETAIN_RAW,OWNER_WEB) || !policy.permits(Purpose.RETAIN_IDENTIFIER,OWNER_WEB)
                    || !policy.permits(Purpose.RETAIN_DERIVED,OWNER_WEB) || grant.version()!=first.rightsVersion()
                    || !grant.family().equals(first.evidence().sourceFamily()) || !grant.market().equals(first.market())
                    || first.evidence().fingerprint()!=null && !policy.permits(Purpose.RETAIN_DIGEST,OWNER_WEB)
                    || first.expiresAt().isAfter(grant.expiresAt()) || !first.expiresAt().isAfter(Instant.now())
                    || policy.cacheSeconds()<=0 || first.expiresAt().isAfter(first.time().receivedAt().plusSeconds(policy.cacheSeconds()))
                    || first.time().privateImport() && first.time().confirmedAt()==null
                    || "LOCAL".equals(grant.protocol()) && !first.time().privateImport()) throw denied();
            for (var f : facts) {
                if (!policy.fields().contains(f.metric()) || !sameDocument(first,f)
                        || !f.conversions().isEmpty() || !f.checks().isEmpty() || !f.conflicts().isEmpty())
                    throw new IllegalArgumentException("unbound_evidence");
            }
            if (db.document(owner,first,grant.policyVersion(),times(first.time()))==0) {
                var prior=resolveAll(owner,facts.stream().map(Fact::ref).toList(),Instant.now(),KnowledgeView.SYSTEM,
                        Purpose.READ,OWNER_WEB);
                if (prior.size()!=facts.size() || !new HashSet<>(prior).containsAll(facts))
                    throw new IllegalArgumentException("revision_conflict");
                return false;
            }
            for (var f : facts) {
                ObjectNode qualifiers = json.valueToTree(f);
                qualifiers.remove(List.of("ref","metric","market","scope","dimensions","raw","value","text",
                        "unit","currency","scale","time","rightsRef","rightsVersion","expiresAt"));
                if (!dependencies.isEmpty()) qualifiers.set("dependsOn",json.valueToTree(dependencies.stream().sorted().toList()));
                ((ObjectNode)qualifiers.get("evidence")).remove(List.of("sourceFamily","externalDocId","sourceVersion",
                        "locator","fingerprint","extractorVersion"));
                db.fact(owner,f,json.writeValueAsString(f.dimensions()),f.quality().presence().wire(),
                        json.writeValueAsString(qualifiers));
            }
            db.append(owner,first.ref(),UUID.randomUUID(),Event.SUPPLEMENT.name(),null,null,times(first.time()));
            return true;
        }));
    }

    /** A live read can contribute to a later local portfolio refresh only with complete authorization.
     * A quote in per-share units is on the unadjusted basis at its observed tick. Never synthesize
     * that basis for a contract, an unconfirmed multiplier, a delayed tick or a partial response. */
    public void retainQuotes(String owner,ReadResult result,Set<UUID> grants) {
        if (!grants.contains(result.rightsRef()) || grants.size()<2 || !result.gaps().isEmpty()
                || !Long.valueOf(0L).equals(result.costMicros()) || result.items().isEmpty() || result.items().size()>500 || result.items().stream().anyMatch(i->
                    !i.quality().equals(Quality.available()) || i.subject().listingId()==null
                    || !i.fields().keySet().containsAll(Set.of("price","observedAt","zone","currency","session")) || !"realtime".equals(i.fields().get("delayStatus"))
                    || !"none".equals(i.fields().get("adjustment")) || !"0".equals(i.fields().get("tradeStatus"))
                    || !Set.of("regular","pre","post").contains(i.fields().get("session")))) return;
        var current=rights.db().currentBatch(owner,grants);
        if (current.size()!=grants.size()) throw denied();
        var source=current.stream().filter(g->g.id().equals(result.rightsRef())).findFirst().orElseThrow(EvidenceStore::denied);
        var policy=rights.policy(source);
        if (current.stream().noneMatch(g->rights.policy(g).fields().contains("identity"))) return;
        if (!"quote".equals(source.dataset()) || source.version()!=result.rightsVersion() || policy.delaySeconds()!=0
                || !Long.valueOf(0L).equals(policy.unitCostMicros()) || !source.family().equals(result.sourceFamily()) || !Set.of("fuyao","longbridge").contains(source.family())
                || !policy.fields().containsAll(Set.of("price","unadjustedPerShare"))
                || !policy.permits(Purpose.RETAIN_RAW,OWNER_WEB)) return;
        long ttl=86400;
        var deadline=source.expiresAt();
        for (var g:current) {
            var p=rights.policy(g);
            for (var use:List.of(Purpose.READ,Purpose.CALCULATE,Purpose.DISPLAY,Purpose.REPLAY,Purpose.RETAIN,
                    Purpose.RETAIN_IDENTIFIER,Purpose.RETAIN_DERIVED))
                if (!p.permits(use,OWNER_WEB)) return;
            ttl=Math.min(ttl,p.cacheSeconds());
            if (deadline.isAfter(g.expiresAt())) deadline=g.expiresAt();
        }
        if (ttl<=0) return;
        var dependencies=new HashSet<>(grants);
        dependencies.remove(source.id());
        var rows=new ArrayList<Fact>();
        for (var item:result.items()) {
            var fields=item.fields();
            var tick=Instant.parse(fields.get("observedAt"));
            var received=item.time().receivedAt();
            if (tick.isAfter(received) || !item.sourceVersion().equals(tick.toString())
                    || !item.time().zone().equals(fields.get("zone")) || tick.isBefore(received.minusSeconds(60))
                    || !tick.equals(item.time().publishedAt()) || item.time().privateImport()) return;
            String zone=fields.get("zone");
            var day=tick.atZone(ZoneId.of(zone)).toLocalDate();
            String session=fields.get("session");
            var period=new Fact.Period(null,day,"instant",null,null,day,session,zone,tick,null);
            var expiry=received.plusSeconds(ttl);
            if (expiry.isAfter(deadline)) expiry=deadline;
            expiry=expiry.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
            if (!expiry.isAfter(Instant.now())) return;
            String price=fields.get("price");
            if (Fact.decimal(price).signum()<=0) return;
            var dims=Map.of("delayStatus","realtime","adjustment","none","multiplier","1","tradeStatus","0",
                    "corporateActionBasis",tick.toString(),"realtimeUntil",tick.plusSeconds(60).toString());
            String version=tick.toString();
            String locator=item.locator();
            var ref=new FactRef(UUID.nameUUIDFromBytes(json.writeValueAsBytes(List.of(source.id(),locator,version))),
                    1,"price","quote/1");
            var proof=new Fact.Provenance(source.family(),locator,version,locator,null,null,"quote/1",null);
            rows.add(new Fact(ref,item.subject(),source.market(),"price","quote","1","listing","perShare","unadjusted",
                    dims,period,price,price,null,"price",fields.get("currency"),"1","reported",null,List.of(),item.time(),
                    proof,item.quality(),source.id(),source.version(),expiry,0L,List.of(),List.of()));
        }
        tx.executeWithoutResult(status->{
            var refs=rows.stream().map(Fact::ref).toList();
            var prior=resolveAll(owner,refs,Instant.now(),KnowledgeView.SYSTEM,Purpose.READ,OWNER_WEB);
            var known=new HashMap<FactRef,Fact>();
            for (var f:prior) known.put(f.ref(),f);
            for (var row:rows) {
                var old=known.get(row.ref());
                if (old==null) record(owner,List.of(row),dependencies);
                else if (!old.subject().listingId().equals(row.subject().listingId()) || !old.currency().equals(row.currency())
                        || Fact.decimal(old.value()).compareTo(Fact.decimal(row.value()))!=0)
                    throw new IllegalArgumentException("conflicting_tick");
            }
        });
    }

    private static boolean sameDocument(Fact a, Fact b) {
        return a.ref().documentId().equals(b.ref().documentId()) && a.ref().rev()==b.ref().rev()
                && a.ref().mappingVersion().equals(b.ref().mappingVersion()) && a.market().equals(b.market())
                && a.subject().issuerId().equals(b.subject().issuerId()) && a.time().equals(b.time())
                && a.rightsRef().equals(b.rightsRef()) && a.rightsVersion()==b.rightsVersion()
                && a.expiresAt().equals(b.expiresAt()) && a.evidence().sourceFamily().equals(b.evidence().sourceFamily())
                && a.evidence().sourceVersion().equals(b.evidence().sourceVersion())
                && a.evidence().externalDocId().equals(b.evidence().externalDocId())
                && a.evidence().extractorVersion().equals(b.evidence().extractorVersion())
                && Objects.equals(a.evidence().fingerprint(),b.evidence().fingerprint());
    }

    public Optional<Fact> resolve(String owner, FactRef ref, Instant asOf, KnowledgeView view,
                                  Purpose purpose, String destination) {
        return db.resolve(owner,ref,asOf,view.wire(),purpose.name(),destination).map(s -> json.readValue(s,Fact.class));
    }

    public List<Fact> resolveAll(String owner, Collection<FactRef> refs, Instant asOf, KnowledgeView view,
                                 Purpose purpose, String destination) {
        if (refs.isEmpty()) return List.of();
        if (refs.size()>4096) throw new IllegalArgumentException("evidence_size");
        // A projection's row and evidence ids are ordinal. Database scan order must not change cell identity.
        var byRef=new HashMap<FactRef,Fact>();
        for (var row:db.batch(owner,json.writeValueAsString(refs),asOf,view.wire(),purpose.name(),destination)) {
            var fact=json.readValue(row,Fact.class);
            byRef.put(fact.ref(),fact);
        }
        return refs.stream().distinct().map(byRef::get).filter(Objects::nonNull).toList();
    }

    /** Reconstruct the historical record. Active projections additionally call resolve to honor later withdrawals. */
    public List<Fact> history(String owner, Subject subject, String metric, LocalDate from, LocalDate end,
                              Instant asOf, KnowledgeView view, Purpose purpose, String destination) {
        var rows = db.history(owner,subject.issuerId(),subject.securityId(),subject.listingId(),metric,from,end,
                asOf,view.wire(),purpose.name(),destination);
        if (rows.size()>256) throw new IllegalArgumentException("narrow_period");
        var facts = rows.stream().map(s -> json.readValue(s, Fact.class)).toList();
        return EvidenceComparison.reconcile(facts);
    }

    public boolean event(String owner, FactRef target, boolean wholeDocument, UUID id, Event event,
                         FactRef replacement, InformationTime time) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            var source = db.source(owner,target).orElseThrow(EvidenceStore::denied);
            if (!rights.allows(owner,List.of(source),Purpose.RETAIN,OWNER_WEB)
                    || event==Event.SUPERSEDE && replacement==null || event==Event.WITHDRAW && replacement!=null)
                throw denied();
            if (replacement!=null) {
                var now = Instant.now();
                var before=resolve(owner,target,now,KnowledgeView.SYSTEM,Purpose.READ,OWNER_WEB).orElseThrow(EvidenceStore::denied);
                var next=resolve(owner,replacement,now,KnowledgeView.SYSTEM,Purpose.READ,OWNER_WEB).orElseThrow(EvidenceStore::denied);
                if (!before.subject().issuerId().equals(next.subject().issuerId())
                        || !wholeDocument && (!before.metric().equals(next.metric()) || !before.dimensions().equals(next.dimensions())
                        || !before.period().end().equals(next.period().end()) || !before.scope().equals(next.scope()))
                        || target.equals(replacement)) throw new IllegalArgumentException("wrong_replacement");
            }
            return db.append(owner,target,id,event.name(),wholeDocument?null:target.factKey(),
                    replacement==null?null:json.writeValueAsString(replacement),times(time))==1;
        }));
    }

    public void freeze(String owner, Snapshot snapshot) {
        tx.executeWithoutResult(status -> {
            var refs = snapshot.rightsRef();
            if (snapshot.members().size()>4096 || !snapshot.expiresAt().isAfter(Instant.now())
                    || !rights.allows(owner,refs,Purpose.RETAIN,OWNER_WEB)
                    || !rights.allows(owner,refs,Purpose.REPLAY,OWNER_WEB)
                    || rights.db().currentBatch(owner,refs).stream().anyMatch(r->r.expiresAt().isBefore(snapshot.expiresAt())))
                throw denied();
            var members=resolveAll(owner,snapshot.members(),snapshot.asOf(),snapshot.view(),Purpose.REPLAY,OWNER_WEB);
            if (members.size()!=snapshot.members().size() || members.stream().anyMatch(f->!refs.contains(f.rightsRef())
                    || f.expiresAt().isBefore(snapshot.expiresAt()))) throw denied();
            db.freeze(owner,snapshot,snapshot.view().wire());
            if (!snapshot.members().isEmpty()) db.members(owner,snapshot);
            db.grants(owner,snapshot);
        });
    }

    public Optional<Snapshot> snapshot(String owner, UUID id, Purpose purpose, String destination) {
        return db.load(owner,id).map(s -> json.readValue(s, Snapshot.class))
                .filter(s -> rights.allows(owner,s.rightsRef(),purpose,destination)
                        && rights.allows(owner,s.rightsRef(),Purpose.REPLAY,OWNER_WEB)
                        && resolveAll(owner,s.members(),s.asOf(),s.view(),purpose,destination).size()==s.members().size());
    }

    public void expire(String owner) {
        tx.executeWithoutResult(status -> {
            db.expireRights(owner);
            db.expireSnapshots(owner);
            db.expireDocuments(owner);
        });
    }
    private static IllegalArgumentException denied() { return new IllegalArgumentException("source_unavailable"); }
}
