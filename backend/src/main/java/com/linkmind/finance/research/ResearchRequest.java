package com.linkmind.finance.research;

import com.linkmind.conversation.assistant.Origin;
import com.linkmind.finance.calculation.CalcInput;
import com.linkmind.finance.calculation.Operand;
import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.Fact;
import java.util.function.Supplier;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.research.Research.*;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.*;
import java.util.*;

import static com.linkmind.finance.research.Claim.check;

/** The tool accepts references, never a materialized fact, result, permit or author. */
final class ResearchRequest {
    private static final String LAYOUT = """
            Optional plan is a JSON string with root and nodes only. Dataset claims uses label kind and
            columns finding, state, author, support, challenge, watch, change. Omit unless useful.
            """;

    static Definition read(ObjectMapper json) {
        return new Definition("read_research", """
                Find original research in this conversation by subject query. Returns references and only separately permitted numeric fields.
                Use researchId to open a version (rev or asOf ISO UTC), or display the unique match.
                Use reviewFrom to compare the opened revision with an earlier original, including counterexamples.
                Explicit owner-selected saved ids may be read across topics. display=false only looks up ids.
                """ + LAYOUT, json.readTree("""
                {"type":"object","additionalProperties":false,"properties":{
                  "query":{"type":"string","maxLength":160},"offset":{"type":"integer","minimum":0,"maximum":1000},
                  "researchId":{"type":"string"},"rev":{"type":"integer","minimum":1},
                  "asOf":{"type":"string"},"reviewFrom":{"type":"integer","minimum":1},"display":{"type":"boolean"},"plan":{"type":"string"}}}
                """),1,false);
    }

    static Definition write(ObjectMapper json) {
        return new Definition("save_research", """
                Only when asked to draft or maintain research. Alone. Creates a deletable draft or appends
                an explicit change to an existing researchId at expectedHead. Pass only new or changed claims,
                reuse id to correct. No subscriptions or memory. asOf is the knowledge cutoff in ISO UTC.
                Use field (metric, actual end date) in an admitted filing or selected financial result, or a verified
                fact reference. User tables can only be quoted as unverified statements, never audited facts.
                Facts/statements need one support fact. Derived needs method, nodeId, and input facts with operand
                roles. Never give generated text for these three. Inference needs support. Hypotheses and
                inferences need alternatives, invalidation, and a challenge or concrete gap. Unknowns need a gap.
                A hypothesis may freeze a test. Its metric and optional price are fact claim ids in evidence.
                Record the threshold as an assumption. Keep those ids when appending later observations.
                Only if supplied, invalidProbability is the original binary probability of that failure, 0 to 1.
                quoteOwner requires the exact whole current owner message as a hypothesis. Never invent a ref.
                """ + LAYOUT, json.readTree("""
                {"type":"object","additionalProperties":false,"required":["expectedHead","subject","asOf","view","method","change","claims"],
                 "properties":{"researchId":{"type":"string"},"expectedHead":{"type":"integer","minimum":0},
                  "subject":{"type":"string"},"asOf":{"type":"string"},"view":{"type":"string","enum":["public","provider","system"]},
                  "method":{"type":"string"},"change":{"type":"string"},"plan":{"type":"string"},
                  "claims":{"type":"array","minItems":1,"maxItems":64,"items":{"type":"object","additionalProperties":false,
                   "required":["kind","evidence"],"properties":{"id":{"type":"string"},
                    "kind":{"type":"string","enum":["fact","statement","derived","inference","hypothesis","unknown"]},
                    "text":{"type":"string"},"quoteOwner":{"type":"boolean"},"horizon":{"type":"string"},
                    "state":{"type":"string","enum":["untested","supported","challenged","refuted","pending","insufficient","superseded"]},
                    "alternatives":{"type":"array","items":{"type":"string"}},"nextCheck":{"type":"string"},"invalidation":{"type":"string"},
                    "method":{"type":"string"},"nodeId":{"type":"string"},
                    "test":{"type":"object","additionalProperties":false,"required":["metric","invalidIf","threshold","end"],
                     "properties":{"metric":{"type":"string"},"price":{"type":"string"},"end":{"type":"string"},
                      "invalidIf":{"type":"string","enum":["below","atMost","above","atLeast"]},"threshold":{"type":"string"},
                      "invalidProbability":{"type":"string"},"scenario":{"type":"string","enum":["hold","wait","noAction"]}}},
                    "evidence":{"type":"array","minItems":1,"maxItems":32,"items":{"type":"object","additionalProperties":false,
                     "required":["role"],"properties":{"role":{"type":"string","enum":["support","challenge","gap","input"]},
                      "claim":{"type":"string"},"gap":{"type":"string"},"operand":{"type":"string"},
                      "field":{"type":"object","additionalProperties":false,"required":["metric","end"],
                       "properties":{"metric":{"type":"string"},"end":{"type":"string"}}},
                      "fact":{"type":"object","additionalProperties":false,"required":["documentId","rev","factKey","mappingVersion"],
                       "properties":{"documentId":{"type":"string"},"rev":{"type":"integer"},"factKey":{"type":"string"},
                        "mappingVersion":{"type":"string"}}}}}}}}}}}
                """),1,false);
    }

    record Lookup(UUID id, Integer rev, Instant capturedBy, String query, int offset, boolean display, Integer reviewFrom) {}

    static Lookup lookup(JsonNode args) {
        only(args,"researchId","rev","asOf","query","offset","display","plan","reviewFrom");
        UUID id = uuid(args,"researchId");
        Integer rev = args.has("rev") ? integer(args,"rev") : null;
        Instant at = args.has("asOf") ? Instant.parse(string(args,"asOf")) : null;
        check(rev == null || rev > 0 && at == null);
        int offset = args.has("offset") ? integer(args,"offset") : 0;
        String query = args.has("query") ? string(args,"query") : "";
        check(query.isEmpty() || Claim.valid(query,160));
        check(offset >= 0 && offset <= 1000 && (id == null ? rev == null && at == null : offset == 0 && query.isEmpty()));
        check(at == null || !at.isAfter(Instant.now()));
        boolean display = flag(args,"display",true);
        check(display || !args.has("plan"));
        Integer from = args.has("reviewFrom") ? integer(args,"reviewFrom") : null;
        check(from == null || display && from > 0 && (rev == null || from < rev));
        return new Lookup(id,rev,at,query,offset,display,from);
    }

    static ResearchArchive.Edit edit(JsonNode args, Origin origin, List<Claim> prior, Supplier<List<Fact>> filings) {
        only(args,"researchId","expectedHead","subject","asOf","view","method","change","claims","plan");
        var facts = new ArrayList<Fact>();
        var merged = new LinkedHashMap<UUID,Claim>();
        prior.forEach(c -> merged.put(c.id(),c));
        var ids = new HashSet<UUID>();
        var items = array(args,"claims",64);
        if (!items.findValues("field").isEmpty()) facts.addAll(filings.get());
        for (var item : items) {
            var claim = claim(item,origin,facts);
            check(ids.add(claim.id()));
            merged.put(claim.id(),claim);
        }
        var view = Arrays.stream(KnowledgeView.values()).filter(v -> v.wire().equals(string(args,"view")))
                .findFirst().orElseThrow(IllegalArgumentException::new);
        return new ResearchArchive.Edit(uuid(args,"researchId"),integer(args,"expectedHead"),string(args,"subject"),
                Instant.parse(string(args,"asOf")),view,ResearchMethod.valueOf(string(args,"method")),string(args,"change"),
                List.copyOf(merged.values()));
    }

    private static Claim claim(JsonNode item, Origin origin, List<Fact> facts) {
        only(item,"id","kind","text","quoteOwner","horizon","state","alternatives","nextCheck","invalidation",
                "method","nodeId","evidence","test");
        var kind = Kind.valueOf(string(item,"kind"));
        boolean sourced = kind == Kind.fact || kind == Kind.derived || kind == Kind.statement;
        var author = flag(item,"quoteOwner",false) ? Author.user : sourced ? Author.system : Author.assistant;
        check(author != Author.user || kind == Kind.hypothesis);
        var state = item.has("state") ? State.valueOf(string(item,"state"))
                : sourced ? State.supported : kind == Kind.unknown ? State.insufficient : State.untested;
        var evidence = new ArrayList<Claim.Evidence>();
        var inputs = new ArrayList<Operand>();
        for (var e : array(item,"evidence",32)) {
            only(e,"role","fact","field","claim","gap","operand");
            var role = Role.valueOf(string(e,"role"));
            var fact = e.has("fact") ? fact(e.get("fact")) : null;
            if (e.has("field")) {
                check(fact == null);
                var field = e.get("field");
                only(field,"metric","end");
                var metric = string(field,"metric");
                var end = LocalDate.parse(string(field,"end"));
                var matching = facts.stream().filter(f -> f.metric().equals(metric) && f.period().end().equals(end)).toList();
                if (matching.size() != 1) throw new IllegalArgumentException("SOURCE_UNAVAILABLE");
                var matched = matching.getFirst();
                if (kind == Kind.statement && !matched.quality().verified() && !item.has("state")) state = State.insufficient;
                fact = matched.ref();
            }
            check((role == Role.input) == e.has("operand"));
            if (role == Role.input) inputs.add(new Operand(string(e,"operand"),fact,null,null));
            evidence.add(new Claim.Evidence(role,fact,uuid(e,"claim"),optional(e,"gap")));
        }
        var alternatives = new ArrayList<String>();
        if (item.has("alternatives")) for (var a : array(item,"alternatives",6)) {
            check(a.isString());
            alternatives.add(a.asString());
        }
        check(kind == Kind.derived || !item.has("method") && !item.has("nodeId"));
        var formula = kind == Kind.derived ? new Claim.Formula(
                new CalcInput(string(item,"method"),"2",inputs,List.of()),string(item,"nodeId")) : null;
        var quotation = author == Author.user ? new Claim.Quotation(origin.messageId(),origin.messageRevision()) : null;
        return new Claim(item.has("id") ? uuid(item,"id") : UUID.randomUUID(),kind,optional(item,"text"),author,
                optional(item,"horizon"),state,evidence,alternatives,
                item.has("nextCheck") ? LocalDate.parse(string(item,"nextCheck")) : null,optional(item,"invalidation"),
                formula,quotation,item.has("test") ? test(item.get("test")) : null);
    }

    private static ResearchReview.Test test(JsonNode item) {
        only(item,"metric","invalidIf","threshold","end","price","scenario","invalidProbability");
        return new ResearchReview.Test(uuid(item,"metric"),ResearchReview.Relation.valueOf(string(item,"invalidIf")),
                string(item,"threshold"),LocalDate.parse(string(item,"end")),uuid(item,"price"),
                item.has("scenario") ? ResearchReview.Decision.valueOf(string(item,"scenario")) : null,
                optional(item,"invalidProbability"));
    }

    private static FactRef fact(JsonNode f) {
        only(f,"documentId","rev","factKey","mappingVersion");
        return new FactRef(uuid(f,"documentId"),integer(f,"rev"),string(f,"factKey"),string(f,"mappingVersion"));
    }

    private static void only(JsonNode node, String... fields) {
        check(node != null && node.isObject() && Set.of(fields).containsAll(node.propertyNames()));
    }

    private static JsonNode array(JsonNode item, String name, int max) {
        var values = item.path(name);
        check(values.isArray() && !values.isEmpty() && values.size() <= max);
        return values;
    }

    private static boolean flag(JsonNode args, String field, boolean fallback) {
        if (!args.has(field)) return fallback;
        check(args.get(field).isBoolean());
        return args.get(field).asBoolean();
    }

    private static String string(JsonNode args, String field) {
        check(args.path(field).isString());
        return args.get(field).asString();
    }

    static String optional(JsonNode args, String field) {
        return args.has(field) ? string(args,field) : null;
    }

    static int integer(JsonNode args, String field) {
        check(args.path(field).isIntegralNumber() && args.get(field).canConvertToInt());
        return args.get(field).asInt();
    }

    static UUID uuid(JsonNode args, String field) {
        if (!args.has(field)) return null;
        String value = string(args,field);
        var id = UUID.fromString(value);
        check(id.toString().equals(value));
        return id;
    }

    private ResearchRequest() {}
}
