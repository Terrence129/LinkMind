package com.linkmind.finance.result;

import com.linkmind.finance.data.evidence.Snapshot;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.input.PrivateInputs.Material;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.PortfolioScenario;
import com.linkmind.finance.portfolio.PortfolioScenario.Shock;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/** A portfolio version and an ordered set of immutable, authorized market imports.
 * No holdings, account names, raw prices or model-supplied source labels in result storage. */
record PortfolioBase(Snapshot snapshot, List<UUID> inputs, Snapshot observations) {
    PortfolioBase {
        inputs=List.copyOf(inputs);
        if (inputs.isEmpty() || inputs.size()>32 || new HashSet<>(inputs).size()!=inputs.size()
                || !inputs.getFirst().equals(snapshot.portfolioVersion()) || snapshot.view()!=KnowledgeView.SYSTEM
                || observations!=null && (observations.portfolioVersion()!=null || observations.view()!=snapshot.view()
                || !observations.asOf().equals(snapshot.asOf()) || !observations.members().equals(snapshot.members())
                || observations.expiresAt().isBefore(snapshot.expiresAt())))
            throw new IllegalArgumentException("invalid_portfolio_base");
    }

    static PortfolioBase freeze(List<Material> materials) { return freeze(materials,null); }

    static PortfolioBase freeze(List<Material> materials,Snapshot observations) {
        var holdings=materials.stream().filter(m->m.portfolio()!=null).toList();
        if (holdings.size()!=1) throw new IllegalArgumentException("require_one_portfolio");
        var version=holdings.getFirst().portfolio().portfolioVersion();
        var inputs=new ArrayList<UUID>();
        inputs.add(version);
        for (var m:materials) {
            if (m.portfolio()==null) inputs.add(m.privateInputRef());
            else if (!version.equals(m.privateInputRef())) throw new IllegalArgumentException("portfolio_mismatch");
            if (m.market()==null) throw new IllegalArgumentException("missing_market");
        }
        var cutoff=materials.stream().map(Material::confirmedAt).max(Instant::compareTo).orElseThrow();
        var expiry=materials.stream().map(Material::expiresAt).min(Instant::compareTo).orElseThrow();
        if (observations!=null) {
            if (cutoff.isAfter(observations.asOf())) throw new IllegalArgumentException("market_precedes_input");
            cutoff=observations.asOf();
            if (observations.expiresAt().isBefore(expiry)) expiry=observations.expiresAt();
        }
        if (!cutoff.isBefore(expiry)) throw new IllegalArgumentException("expired");
        var snapshot=new Snapshot(UUID.randomUUID(),version,cutoff,KnowledgeView.SYSTEM,
                observations==null?List.of():observations.members(),rights(materials,observations),expiry);
        return new PortfolioBase(snapshot,inputs,observations);
    }

    private static List<UUID> rights(List<Material> materials,Snapshot observations) {
        var refs=new TreeSet<UUID>();
        materials.forEach(m->refs.add(m.rightsRef()));
        if (observations!=null) refs.addAll(observations.rightsRef());
        return List.copyOf(refs);
    }

    record Read(PortfolioScenario scenario,long privacyEpoch,boolean persistent) {}

    Read read(Function<UUID,Material> resolve,List<Shock> shocks) {
        return read(resolve,shocks,null);
    }

    Read read(Function<UUID,Material> resolve,List<Shock> shocks,Portfolio.Market latest) {
        if ((observations==null)!=(latest==null)) throw new IllegalArgumentException("missing_observations");
        var materials=inputs.stream().map(resolve).toList();
        var head=materials.getFirst();
        var rights=rights(materials,observations);
        if (!rights.equals(snapshot.rightsRef()) || head.portfolio()==null
                || !head.portfolio().portfolioVersion().equals(snapshot.portfolioVersion())
                || materials.stream().anyMatch(m->m.confirmedAt().isAfter(snapshot.asOf())
                    || m.expiresAt().isBefore(snapshot.expiresAt())))
            throw new IllegalArgumentException("invalid_dependencies");
        var original=head.market();
        var quotes=new ArrayList<Portfolio.Quote>();
        var fx=new ArrayList<Portfolio.Fx>();
        var actions=new ArrayList<>(original.actions());
        Instant cutoff=null;
        for (var extra:materials.subList(1,materials.size())) {
            var market=extra.market();
            if (extra.portfolio()!=null || market==null || !Set.of("quote","fx","action").contains(extra.kind()))
                throw new IllegalArgumentException("invalid_supplement");
            if (cutoff==null || market.asOf().isAfter(cutoff)) cutoff=market.asOf();
            quotes.addAll(market.quotes());
            fx.addAll(market.fx());
            actions.addAll(market.actions());
        }
        if (latest!=null) {
            if (!latest.asOf().equals(snapshot.asOf()) || !quotes.isEmpty() || !fx.isEmpty())
                throw new IllegalArgumentException("mixed_snapshots");
            cutoff=latest.asOf();
            quotes.addAll(latest.quotes());
            fx.addAll(latest.fx());
        }
        // Only the embedded initial snapshot can stand alone. Never carry missing old quotes or FX into a refresh.
        var market=cutoff==null ? original : new Portfolio.Market(cutoff,quotes,fx,actions);
        return new Read(new PortfolioScenario(head.portfolio(),market,shocks),head.privacyEpoch(),
                materials.stream().allMatch(Material::saved));
    }

    @Override public String toString() { return "PortfolioBase[restricted]"; }
}
