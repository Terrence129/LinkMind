package com.linkmind.finance.research;

import com.linkmind.finance.calculation.CalcInput;
import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.research.Research.*;

import java.time.LocalDate;
import java.util.*;

/** A stored argument, never accepted directly from a model. Facts and numbers carry no generated text. */
record Claim(UUID id, Kind kind, String text, Author author, String horizon, State state,
             List<Evidence> evidence, List<String> alternatives, LocalDate nextCheck, String invalidation,
             Formula formula, Quotation quotation, ResearchReview.Test test) {

    Claim(UUID id, Kind kind, String text, Author author, String horizon, State state,
          List<Evidence> evidence, List<String> alternatives, LocalDate nextCheck, String invalidation,
          Formula formula, Quotation quotation) {
        this(id,kind,text,author,horizon,state,evidence,alternatives,nextCheck,invalidation,formula,quotation,null);
    }

    record Quotation(UUID messageId, String revision) {
        Quotation {
            check(messageId != null && revision != null && revision.matches("[a-f0-9]{64}"));
        }
    }

    record Evidence(Role role, FactRef fact, UUID claim, String gap) {
        Evidence {
            check(role != null);
            if (role == Role.gap) check(fact == null && claim == null && valid(gap, 320));
            else check((fact != null) != (claim != null) && gap == null);
        }
    }

    record Formula(CalcInput input, String nodeId) {
        Formula {
            check(input != null && valid(nodeId, 80));
            // Archive only closed, reproducible graphs. A transient output id is not an operand.
            check(input.operands().stream().allMatch(o -> o.factRef() != null) && input.scenario().isEmpty());
        }
    }

    Claim {
        check(id != null && kind != null && author != null && state != null);
        evidence = List.copyOf(evidence);
        alternatives = List.copyOf(alternatives);
        check(evidence.size() <= 32 && new HashSet<>(evidence).size() == evidence.size());
        check(alternatives.size() <= 6 && alternatives.stream().allMatch(a -> valid(a, 320)));
        check(horizon == null || valid(horizon, 120));
        check(invalidation == null || valid(invalidation, 320));
        check((kind == Kind.derived) == (formula != null));
        check((author == Author.user) == (quotation != null));
        boolean sourced = kind == Kind.fact || kind == Kind.statement || kind == Kind.derived;
        check(sourced == (author == Author.system));
        if (sourced) {
            check(text == null && (state == State.supported || kind == Kind.statement && state == State.insufficient)
                    && alternatives.isEmpty() && horizon == null
                    && invalidation == null && nextCheck == null);
            if (kind == Kind.derived) {
                check(evidence.size() == formula.input().operands().size());
                for (int i = 0; i < evidence.size(); i++) {
                    var item = evidence.get(i);
                    check(item.role() == Role.input && formula.input().operands().get(i).factRef().equals(item.fact()));
                }
            } else check(evidence.size() == 1 && evidence.getFirst().fact() != null
                    && evidence.getFirst().role() == Role.support);
        } else {
            check(valid(text, 800) && !evidence.isEmpty());
            check(evidence.stream().noneMatch(e -> e.role() == Role.input));
            if (kind == Kind.unknown) {
                check(state == State.insufficient && evidence.stream().allMatch(e -> e.role() == Role.gap));
            } else {
                check(!alternatives.isEmpty() && invalidation != null);
                boolean support = evidence.stream().anyMatch(e -> e.role() == Role.support);
                boolean challenge = evidence.stream().anyMatch(e -> e.role() == Role.challenge);
                check(kind != Kind.inference || support);
                check(state != State.supported || support);
                check(state != State.refuted && state != State.challenged || challenge);
                check(challenge || evidence.stream().anyMatch(e -> e.role() == Role.gap));
                check(state != State.pending || nextCheck != null);
            }
        }
    }

    static boolean valid(String value, int length) {
        return value != null && !value.isBlank() && value.length() <= length
                && value.codePoints().noneMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT);
    }

    static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("INVALID_RESEARCH");
    }

    static List<Claim> validate(List<Claim> claims) {
        check(!claims.isEmpty() && claims.size() <= 64);
        var byId = new LinkedHashMap<UUID, Claim>();
        for (var claim : claims) check(byId.put(claim.id, claim) == null);
        var visited = new HashSet<UUID>();
        for (var claim : claims) {
            visit(claim,byId,visited,new HashSet<>());
            if (claim.test != null) claim.test.validate(claim,byId);
        }
        return List.copyOf(claims);
    }

    private static void visit(Claim c, Map<UUID, Claim> claims, Set<UUID> visited, Set<UUID> path) {
        if (visited.contains(c.id)) return;
        check(path.add(c.id));
        for (var e : c.evidence) {
            if (e.claim() == null) continue;
            var other = claims.get(e.claim());
            check(other != null && other.kind != Kind.unknown && other.state != State.superseded);
            if (other.state == State.insufficient)
                check(c.kind == Kind.hypothesis && (c.state == State.pending || c.state == State.untested));
            visit(other, claims, visited, path);
        }
        path.remove(c.id);
        visited.add(c.id);
    }

    /** The same transitive dependency rule drives correction diffs and partial withdrawal. */
    static Set<UUID> affected(List<Claim> claims, Collection<UUID> seeds) {
        var affected = new LinkedHashSet<>(seeds);
        boolean added;
        do {
            added = false;
            for (var claim : claims)
                if (claim.evidence.stream().anyMatch(e -> e.claim != null && affected.contains(e.claim)))
                    added |= affected.add(claim.id);
        } while (added);
        return affected;
    }

    static List<UUID> changes(List<Claim> previous, List<Claim> next) {
        var before = new HashMap<UUID, Claim>();
        previous.forEach(c -> before.put(c.id, c));
        var changed = new LinkedHashSet<UUID>();
        for (var claim : next) {
            var old = before.remove(claim.id);
            if (!claim.equals(old)) changed.add(claim.id);
        }
        changed.addAll(before.keySet());
        return List.copyOf(affected(next, changed));
    }

    @Override public String toString() { return "Claim[" + kind + "]"; }
}
