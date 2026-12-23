package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.Quality;
import java.util.Map;

/** Request-scoped inputs resolved and authorized outside the pure evaluator. Never populated from tool JSON. */
public record VerifiedFacts(Map<FactRef, Entry> facts, Map<String, Entry> nodes) {
    public VerifiedFacts {
        facts = Map.copyOf(facts);
        nodes = Map.copyOf(nodes);
    }

    public record Entry(Operand.Quantity quantity, Quality quality) {}

    public static VerifiedFacts empty() { return new VerifiedFacts(Map.of(), Map.of()); }
}
