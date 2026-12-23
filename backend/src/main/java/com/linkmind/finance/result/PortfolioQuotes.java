package com.linkmind.finance.result;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioScenario;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static com.linkmind.finance.data.source.KnowledgeView.SYSTEM;

/** Read only previously obtained, authorized observations. Nothing in this adapter dispatches identifiers. */
@Component
public record PortfolioQuotes(EvidenceStore evidence, Observations db) {
    public record Refresh(Snapshot snapshot, Market market) {
        @Override public String toString() { return "Refresh[restricted]"; }
    }

    @Mapper
    public interface Observations {
        // Use E's temporal and field-level visibility constraints before ranking. A tied observation is ambiguous.
        String ELIGIBLE = EvidenceMapper.READ + EvidenceMapper.VISIBLE + EvidenceMapper.NOT_WITHDRAWN + """
                  AND d.rights_version=p.rights_version AND d.policy_version=p.policy_version
                  AND p.protocol IN ('REST','MCP') AND p.policy->>'delaySeconds'='0'
                  AND p.policy#>>'{permissions,READ,OWNER_WEB}'='ALLOW'
                  AND p.policy#>>'{permissions,CALCULATE,OWNER_WEB}'='ALLOW'
                  AND p.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
                  AND p.policy#>>'{permissions,RETAIN_IDENTIFIER,OWNER_WEB}'='ALLOW'
                  AND p.policy#>>'{permissions,RETAIN_DERIVED,OWNER_WEB}'='ALLOW'
                  AND ((p.dataset='quote' AND f.metric='price') OR (p.dataset='fx' AND f.metric='rate'))
                """;

        @Select("WITH candidates(row_data) AS (" + ELIGIBLE + """
                  AND ((f.metric='price' AND f.listing_id IN (
                              SELECT jsonb_array_elements_text(#{listings}::jsonb)::uuid))
                       OR (f.metric='rate' AND jsonb_exists(#{pairs}::jsonb,
                           (f.dimensions->>'base') || '/' || (f.dimensions->>'quote'))))
                ), ranked AS (
                  SELECT row_data, dense_rank() OVER (
                    PARTITION BY row_data::jsonb#>>'{subject,listingId}',
                                 row_data::jsonb#>>'{dimensions,base}',row_data::jsonb#>>'{dimensions,quote}'
                    ORDER BY (row_data::jsonb#>>'{period,observedAt}')::timestamptz DESC) AS recency
                  FROM candidates
                )
                SELECT row_data FROM ranked WHERE recency=1 ORDER BY row_data::jsonb->>'metric',
                    row_data::jsonb#>>'{subject,listingId}',row_data::jsonb#>>'{dimensions,base}' LIMIT 4097
                """)
        List<String> latest(String owner,String listings,String pairs,Instant asOf,String view,String purpose,
                            String destination);

        @Select(ELIGIBLE + """
                  AND EXISTS (SELECT FROM finance_snapshot_member m WHERE m.owner_id=f.owner_id
                      AND m.snapshot_id=#{snapshotId} AND (m.document_id,m.revision,m.fact_key,m.mapping_version)
                        =(f.document_id,f.revision,f.fact_key,f.mapping_version))
                """)
        List<String> members(String owner,UUID snapshotId,Instant asOf,String view,String purpose,String destination);
    }

    /** The caller supplies a result-, revision- and command-bound operation ID and authorizes retention. */
    public Optional<Refresh> refresh(String owner,UUID operationId,PortfolioScenario scenario) {
        return lookup(owner,operationId,scenario,true);
    }

    /** Recovery cannot select new facts or create a receipt for an operation that never completed. */
    public Optional<Refresh> confirmed(String owner,UUID operationId,PortfolioScenario scenario) {
        return lookup(owner,operationId,scenario,false);
    }

    private Optional<Refresh> lookup(String owner,UUID operationId,PortfolioScenario scenario,boolean create) {
        if (operationId==null || owner==null || scenario==null) return Optional.empty();
        var id=UUID.nameUUIDFromBytes(("portfolio-market/"+operationId).getBytes(StandardCharsets.UTF_8));
        var portfolio=scenario.portfolio();
        var listings=new TreeSet<UUID>();
        var pairs=new TreeSet<String>();
        for (var row:portfolio.positions()) {
            if (row.instrument()!=null) listings.add(row.instrument());
            if (!row.currency().equals(portfolio.baseCurrency())) {
                pairs.add(row.currency()+"/"+portfolio.baseCurrency());
                pairs.add(portfolio.baseCurrency()+"/"+row.currency());
            }
        }
        int expected=listings.size()+pairs.size()/2;
        if (expected==0 || expected>4096) return Optional.empty();
        try {
            var old=evidence.snapshot(owner,id,Purpose.CALCULATE,OWNER_WEB);
            if (old.isPresent()) {
                var market=readMembers(owner,old.get(),Purpose.CALCULATE);
                require(market.quotes().size()+market.fx().size()==expected);
                validateRefresh(scenario,market);
                return Optional.of(new Refresh(old.get(),market));
            }
            if (!create) return Optional.empty();
            var now=Instant.now().truncatedTo(ChronoUnit.MICROS);
            var rows=db.latest(owner,evidence.json().writeValueAsString(listings),evidence.json().writeValueAsString(pairs),
                    now,SYSTEM.wire(),Purpose.CALCULATE.name(),OWNER_WEB);
            require(rows.size()==expected);
            var facts=rows.stream().map(row->evidence.json().readValue(row,Fact.class)).toList();
            var market=market(facts,now);
            validateRefresh(scenario,market);
            var snapshot=new Snapshot(id,null,now,SYSTEM,facts.stream().map(Fact::ref).toList(),
                    facts.stream().map(Fact::rightsRef).distinct().sorted().toList(),
                    facts.stream().map(Fact::expiresAt).min(Instant::compareTo).orElseThrow());
            evidence.freeze(owner,snapshot);
            return Optional.of(new Refresh(snapshot,market));
        } catch (IllegalArgumentException | DateTimeException denied) {
            return Optional.empty();
        }
    }

    /** Actions stay with their private input revision. Never copy them to the market-only snapshot. */
    private static void validateRefresh(PortfolioScenario scenario,Market market) {
        var checked=new Market(market.asOf(),market.quotes(),market.fx(),scenario.base().actions());
        scenario.refresh(scenario.portfolio(),checked,PortfolioScenario.Policy.end,true);
    }

    /** Resolve exact members, not the current market. A later withdrawal or a changed reader can invalidate replay. */
    public Optional<Market> replay(String owner,Snapshot snapshot,Purpose purpose) {
        if (snapshot==null || snapshot.portfolioVersion()!=null || snapshot.view()!=SYSTEM || snapshot.members().isEmpty()
                || purpose==null || !Set.of(Purpose.DISPLAY,Purpose.CALCULATE,Purpose.EXPORT,Purpose.REPLAY).contains(purpose)
                || evidence.snapshot(owner,snapshot.id(),purpose,OWNER_WEB).filter(snapshot::equals).isEmpty())
            return Optional.empty();
        try {
            return Optional.of(readMembers(owner,snapshot,purpose));
        } catch (IllegalArgumentException | DateTimeException invalid) {
            return Optional.empty();
        }
    }

    private Market readMembers(String owner,Snapshot snapshot,Purpose purpose) {
        require(snapshot.portfolioVersion()==null && snapshot.view()==SYSTEM && !snapshot.members().isEmpty());
        var rows=db.members(owner,snapshot.id(),snapshot.asOf(),SYSTEM.wire(),purpose.name(),OWNER_WEB);
        var members=new HashMap<FactRef,Fact>();
        for (var row:rows) {
            var f=evidence.json().readValue(row,Fact.class);
            members.put(f.ref(),f);
        }
        require(members.keySet().equals(Set.copyOf(snapshot.members())));
        return market(snapshot.members().stream().map(members::get).toList(),snapshot.asOf());
    }

    // Retention expiry grants replay, not liveness. The observation must prove real-time service at capture.
    private static Market market(List<Fact> facts,Instant asOf) {
        var quotes=new ArrayList<Quote>();
        var rates=new ArrayList<Fx>();
        for (var fact:facts) {
            var period=fact.period();
            var dims=fact.dimensions();
            var observed=period.observedAt();
            require(fact.quality().equals(Quality.available()) && fact.conflicts().isEmpty()
                    && !fact.time().privateImport() && fact.time().visible(asOf,SYSTEM)
                    && "instant".equals(period.basis()) && period.tradingDay()!=null && observed!=null
                    && !observed.isAfter(asOf) && (period.effectiveAt()==null || !period.effectiveAt().isAfter(asOf))
                    && Set.of("regular","auction","pre","post").contains(period.session())
                    && "realtime".equals(dims.get("delayStatus")) && !observed.isBefore(asOf.minusSeconds(60))
                    && (!dims.containsKey("realtimeUntil") || Instant.parse(dims.get("realtimeUntil")).isAfter(asOf)));
            var tick=new Tick(fact.evidence().sourceFamily(),observed,fact.time().receivedAt(),
                    period.zone(),period.session(),Delay.realtime);
            var value=Fact.decimal(fact.value());
            if ("price".equals(fact.metric())) {
                require("price".equals(fact.unit()) && "none".equals(dims.get("adjustment"))
                        && dims.containsKey("corporateActionBasis"));
                quotes.add(new Quote(fact.subject().listingId(),fact.currency(),value,
                        Fact.decimal(dims.get("multiplier")),Instant.parse(dims.get("corporateActionBasis")),tick));
            } else {
                require("rate".equals(fact.metric()) && "fx".equals(fact.unit())
                        && fact.currency().equals(dims.get("quote")));
                rates.add(new Fx(dims.get("base"),dims.get("quote"),value,tick));
            }
        }
        return new Market(asOf,quotes,rates,List.of());
    }

    private static IllegalArgumentException unavailable() { return new IllegalArgumentException("market_unavailable"); }
    private static void require(boolean condition) { if (!condition) throw unavailable(); }
}
