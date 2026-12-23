package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.evidence.Quality;

import java.time.LocalDate;
import java.util.*;

import static com.linkmind.conversation.session.Session.digest;

/** One sample per economic period. Re-checking or correcting a period cannot count as another period. */
record ObservationCondition(List<Sample> samples, boolean triggered) {
    record Sample(LocalDate date, String digest, boolean satisfied) {}
    enum Effect { CHANGED, CANDIDATE, CROSSED, CORRECTED, GAP, QUIET }
    record Result(ObservationCondition condition, Effect effect) {}
    static final ObservationCondition EMPTY = new ObservationCondition(List.of(), false);

    ObservationCondition {
        samples = samples == null ? List.of() : List.copyOf(samples);
    }

    Result apply(ObservationSpec spec, Fact fact, boolean correction) {
        boolean candidate = spec.operator() == ObservationSpec.Operator.CHANGE
                && fact.quality().presence()==Quality.Presence.AVAILABLE
                && fact.quality().flags().equals(Set.of(Quality.Flag.UNVERIFIED));
        if ((!fact.quality().verified() && !candidate) || fact.quality().flags().contains(Quality.Flag.PARTIAL)
                || fact.quality().flags().contains(Quality.Flag.STALE)
                || spec.operator() != ObservationSpec.Operator.CHANGE && fact.value() == null) {
            // Missing data breaks a streak. It does not prove recovery from an earlier breach.
            return new Result(new ObservationCondition(List.of(), triggered), Effect.GAP);
        }
        var date = fact.period().end();
        boolean changes = spec.operator() == ObservationSpec.Operator.CHANGE;
        String fingerprint = digest(fact.value() != null
                ? Fact.decimal(fact.value()).stripTrailingZeros().toPlainString() : fact.text());
        var sample = new Sample(date, fingerprint, !changes && spec.satisfied(fact.value()));
        var periods = new TreeMap<LocalDate, Sample>();
        samples.forEach(s -> periods.put(s.date, s));
        var prior = periods.put(date, sample);
        if (sample.equals(prior)) return new Result(this, Effect.QUIET);

        // Keep only the window needed to test the condition. Earlier corrections never move the current period back.
        while (periods.size() > spec.periods()) periods.pollFirstEntry();
        if (!periods.containsKey(date)) return new Result(this, Effect.QUIET);
        if (changes) {
            var effect = candidate ? Effect.CANDIDATE : correction || prior != null ? Effect.CORRECTED : Effect.CHANGED;
            return new Result(new ObservationCondition(List.of(sample), false), effect);
        }

        // A missing fiscal period is unknown, even if both reported endpoints satisfy the test.
        int months = switch (fact.period().basis()) {
            case "annual" -> 12;
            case "quarter", "ytd" -> 3;
            default -> 0;
        };
        if (months>0 && periods.size()>1) {
            var last = periods.lastKey();
            for (var earlier : periods.descendingKeySet().stream().skip(1).toList()) {
                if (Math.abs(java.time.temporal.ChronoUnit.DAYS.between(earlier.plusMonths(months),last))>7) {
                    periods.headMap(earlier,true).clear();
                    return new Result(new ObservationCondition(List.copyOf(periods.values()), triggered), Effect.GAP);
                }
                last = earlier;
            }
        }
        boolean complete = periods.size() == spec.periods();
        boolean all = periods.values().stream().allMatch(Sample::satisfied);
        boolean next = all && (triggered || complete);
        var effect = next && !triggered ? Effect.CROSSED
                : triggered && !next && (correction || prior != null) ? Effect.CORRECTED : Effect.QUIET;
        return new Result(new ObservationCondition(List.copyOf(periods.values()), next), effect);
    }
}
