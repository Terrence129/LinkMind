package com.linkmind.finance.data.instrument;

import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

@Component
public record Instruments(InstrumentMapper db, SourceRights rights, ObjectMapper json, TransactionTemplate tx) {
    public enum Kind { ISSUER, SECURITY, LISTING }
    public enum Link { CLASS_OF, LISTS, REPRESENTS }
    public record Identity(UUID id, Kind kind, String namespace, String externalId, String label, String assetType,
                           String market, String venue, String counter, String currency, LocalDate from, LocalDate to,
                           InformationTime time, String sourceVersion, String locator, UUID rightsRef) {}
    public record Relation(UUID fromId, UUID toId, Link kind, BigDecimal ratio, LocalDate from, LocalDate to,
                           InformationTime time, String sourceVersion, String locator, UUID rightsRef) {}
    public record Match(Subject subject, String symbol, String label, String assetType, String market, String venue,
                        String currency, LocalDate validFrom, LocalDate validTo, UUID underlying, String ratio,
                        List<String> locators, Set<UUID> rightsRefs) {}
    public enum Level { ISSUER, SECURITY, LISTING }

    /** Only server-validated identity documents reach this method. Labels alone never create links. */
    public void register(String owner, List<Identity> versions, List<Relation> links) {
        if (versions.size() + links.size() > 1000) throw new IllegalArgumentException("identity_limit");
        tx.executeWithoutResult(status -> {
            for (var v : versions) {
                checkSource(owner,v.rightsRef,v.locator,v.sourceVersion);
                if (v.externalId.isBlank() || v.label.isBlank() || v.label.length() > 160 || v.externalId.length() > 64
                        || "CIK".equals(v.namespace) && (v.kind!=Kind.ISSUER || !"US".equals(v.market)
                            || !v.externalId.matches("[0-9]{1,10}") || Long.parseLong(v.externalId)==0)
                        || v.kind == Kind.LISTING && !v.currency.matches("[A-Z]{3}"))
                    throw new IllegalArgumentException("invalid_identity");
                db.ensure(owner,v.id,v.kind.name());
                if (!v.kind.name().equals(db.kind(owner,v.id))) throw new IllegalArgumentException("changed_identity");
                db.version(owner,v,json.writeValueAsString(v.time));
            }
            for (var r : links) {
                checkSource(owner,r.rightsRef,r.locator,r.sourceVersion);
                var from = r.kind == Link.LISTS ? Kind.LISTING : Kind.SECURITY;
                var to = r.kind == Link.CLASS_OF ? Kind.ISSUER : Kind.SECURITY;
                if (!from.name().equals(db.kind(owner,r.fromId)) || !to.name().equals(db.kind(owner,r.toId)))
                    throw new IllegalArgumentException("invalid_relation");
                db.relation(owner,r,json.writeValueAsString(r.time));
            }
        });
    }

    private void checkSource(String owner, UUID ref, String locator, String version) {
        var grant = rights.db().current(owner,ref).orElseThrow(() -> new IllegalArgumentException("no_source"));
        var policy = rights.policy(grant);
        if (!policy.fields().contains("identity") || !policy.permits(Purpose.READ,Access.OWNER_WEB)
                || !policy.permits(Purpose.RETAIN,Access.OWNER_WEB) || !policy.permits(Purpose.RETAIN_IDENTIFIER,Access.OWNER_WEB)
                || locator.isBlank() || version.isBlank()) throw new IllegalArgumentException("identity_denied");
    }

    public List<Match> resolve(String owner, String query, String market, LocalDate day, Instant asOf, KnowledgeView view,
                               Level level, Purpose purpose, String destination) {
        if (query == null || query.isBlank() || query.length() > 160) throw new IllegalArgumentException("invalid_query");
        var symbol = query.strip().toUpperCase(Locale.ROOT);
        if (market == null) market = "";
        int split = symbol.lastIndexOf('.');
        if (split > 0 && Set.of("SH","SZ","BJ","HK","US").contains(symbol.substring(split+1))) {
            String venue = symbol.substring(split+1);
            if (!market.isEmpty() && !market.equals(venue)
                    && !("CN".equals(market) && Set.of("SH","SZ","BJ").contains(venue))) return List.of();
            symbol = symbol.substring(0,split);
            market = venue;
        }
        if (symbol.matches("[A-F0-9-]{36}")) symbol = symbol.toLowerCase(Locale.ROOT);
        var rows = db.lookup(owner,symbol,market,day,purpose.name(),destination);
        if (rows.size() > 128) throw new IllegalArgumentException("too_many_candidates");
        var matches = new LinkedHashMap<List<?>,Match>();
        if (level==Level.ISSUER) {
            var issuers=db.issuers(owner,symbol,market,day,purpose.name(),destination);
            if (issuers.size()>128) throw new IllegalArgumentException("too_many_candidates");
            for (var i:issuers) {
                if (!json.readValue(i.time(),InformationTime.class).visible(asOf,view)) continue;
                var subject=new Subject(i.id(),null,null,null,day);
                var match=new Match(subject,null,i.name(),null,null,null,null,i.start(),i.end(),null,null,
                        List.of(i.version()+" · "+i.locator()),Set.of(i.rightsRef()));
                matches.putIfAbsent(Arrays.asList(subject,null,null,null,null),match);
            }
        }
        for (var r : rows) {
            var locators = new ArrayList<String>();
            var refs = new HashSet<UUID>();
            boolean known = true;
            for (var tuple : json.readTree(r.sources())) {
                if (tuple.get(0).isNull()) continue;
                if (!json.treeToValue(tuple.get(0),InformationTime.class).visible(asOf,view)) { known=false; break; }
                refs.add(UUID.fromString(tuple.get(2).asString()));
                locators.add(tuple.get(3).asString() + " · " + tuple.get(1).asString());
            }
            if (!known) continue;
            boolean listing = level == Level.LISTING;
            boolean security = level != Level.ISSUER;
            var subject = new Subject(r.issuer(),security?r.security():null,listing?r.listing():null,listing?r.counter():null,day);
            var ratio = security && r.ratio()!=null ? r.ratio().stripTrailingZeros().toPlainString() : null;
            var match = new Match(subject,listing?r.symbol():null,listing?r.label():security?r.securityName():r.issuerName(),security?r.assetType():null,
                    listing?r.market():null,listing?r.venue():null,listing?r.currency():null,r.start(),r.end(),
                    security?r.underlying():null,ratio,List.copyOf(locators),Set.copyOf(refs));
            matches.putIfAbsent(Arrays.asList(subject,match.underlying(),ratio,match.symbol(),match.currency()),match);
        }
        return List.copyOf(matches.values());
    }
}
