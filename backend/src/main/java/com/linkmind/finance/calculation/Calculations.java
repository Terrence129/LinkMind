package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.Quality;
import java.math.BigDecimal;
import java.util.*;

import static com.linkmind.finance.data.evidence.Quality.Flag.*;
import static com.linkmind.finance.data.evidence.Quality.Presence.*;
import static java.math.MathContext.DECIMAL128;

/** One invocation, no shared state. Inputs are leaves. Edges can only refer to nodes already emitted. */
public final class Calculations {
    private final CalcInput input;
    private final Map<String,Operand.Quantity> quantities = new LinkedHashMap<>();
    private final Map<String,CalcResult.Node> graph = new LinkedHashMap<>();
    private final Set<String> notes = new LinkedHashSet<>();

    private Calculations(CalcInput input, VerifiedFacts facts) {
        this.input = input;
        var replacements = new HashMap<String,Operand>();
        for (var o:input.scenario()) replacements.put(o.role(),o);
        for (var original:input.operands()) {
            var o = replacements.getOrDefault(original.role(),original);
            var entry = resolve(o,facts);
            if (o != original) {
                var base = resolve(original,facts).quantity();
                var next = entry.quantity();
                if (base == null || !base.metric().equals(next.metric()) || !base.unit().equals(next.unit())
                        || !Objects.equals(base.currency(),next.currency()) || !base.period().equals(next.period())
                        || !base.subject().equals(next.subject()) || !base.scope().equals(next.scope())
                        || !base.comparabilityId().equals(next.comparabilityId()) || base.scale()!=next.scale())
                    throw new IllegalArgumentException("scenario_basis_changed");
                note("scenario_override:" + o.role());
            }
            var q = entry.quantity();
            var quality = entry.quality();
            boolean ok = q != null && quality.presence()==AVAILABLE
                    && Collections.disjoint(quality.flags(),Set.of(CONFLICT,SUPERSEDED,PARTIAL));
            if (!ok && quality.presence()==AVAILABLE) quality = new Quality(UNKNOWN,quality.flags(),"unusable_input");
            quantities.put(o.role(),ok?q:null);
            var value = ok ? q.normalized() : null;
            var id = "input."+o.role();
            graph.put(id,new CalcResult.Node(id,"normalize","2",List.of(),ok?plain(value):null,ok?null:quality.reason(),
                    ok?q.unit():null,ok?q.currency():null,1,ok?value.precision():0,ok?q.period():null,quality,o));
        }
    }

    private static VerifiedFacts.Entry resolve(Operand o,VerifiedFacts facts) {
        if (o.literal()!=null) return new VerifiedFacts.Entry(o.literal().quantity(),Quality.available()
                .with(UNVERIFIED,"literal_"+o.literal().author()));
        var entry = o.factRef()!=null ? facts.facts().get(o.factRef()) : facts.nodes().get(o.nodeId());
        if (entry==null) throw new IllegalArgumentException("unresolved_reference");
        return entry;
    }

    public static CalcResult evaluate(CalcInput input, VerifiedFacts facts) {
        var c = new Calculations(input,facts);
        try {
            if (!Accounting.evaluate(input.method(),c) && !Valuation.evaluate(input.method(),c))
                throw new IllegalArgumentException("unknown_method");
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            var reason = invalid.getMessage();
            c.gap("unavailable",reason!=null && reason.matches("[a-zA-Z0-9_]{1,120}")?reason:"invalid_input");
        }
        return new CalcResult(List.copyOf(c.graph.values()),List.copyOf(c.notes));
    }

    public static String methods() { return Accounting.METHODS + " " + Valuation.methods(); }

    Set<String> roles() { return Collections.unmodifiableSet(quantities.keySet()); }
    boolean has(String role) { return quantities.containsKey(role); }

    Operand.Quantity quantity(String role) {
        var q = quantities.get(role);
        if (q == null) throw new IllegalArgumentException("missing_or_conflicting_input");
        return q;
    }

    BigDecimal value(String role) { return quantity(role).normalized(); }

    boolean verified(String role) {
        return has(role) && graph.get("input."+role).quality().equals(Quality.available());
    }

    boolean pristine(String role) {
        var node=graph.get("input."+role);
        return node!=null && node.source().factRef()!=null && node.quality().equals(Quality.available());
    }

    void note(String reason) { notes.add(reason); }

    void emit(String nodeId, BigDecimal value, String unit, String currency, String... roles) {
        add(nodeId,value,unit,currency,null,null,roles);
    }

    void emitPeriod(String nodeId, BigDecimal value, String unit, String currency, Operand.Period period, String... roles) {
        add(nodeId,value,unit,currency,period,null,roles);
    }

    void gap(String nodeId, String reason, String... roles) {
        add(nodeId,null,null,null,null,reason,roles);
    }

    private void add(String id, BigDecimal value, String unit, String currency, Operand.Period period, String reason,
                     String... roles) {
        if (graph.containsKey(id)) throw new IllegalStateException("duplicate_output");
        var flags = EnumSet.noneOf(Quality.Flag.class);
        var inputs = new LinkedHashSet<String>();
        for (var role:roles.length==0?roles().toArray(String[]::new):roles) {
            var inputId = has(role) ? "input."+role : role;
            var source = graph.get(inputId);
            if (source==null) {
                if (reason==null) throw new IllegalArgumentException("missing_input");
                continue;
            }
            inputs.add(inputId);
            flags.addAll(source.quality().flags());
            if (reason==null && source.value()==null) reason="missing_or_conflicting_input";
            if (period==null) period=source.period();
        }
        if (reason!=null) value=null;
        var quality = new Quality(value==null ? UNKNOWN : AVAILABLE,flags,
                reason!=null?reason:flags.isEmpty()?null:"inherited_input_quality");
        graph.put(id,new CalcResult.Node(id,input.method(),input.version(),List.copyOf(inputs),
                value==null?null:plain(value.round(DECIMAL128)),reason,unit,currency,1,
                DECIMAL128.getPrecision(),period,quality,null));
    }

    private static String plain(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
}
