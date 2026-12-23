package com.linkmind.finance.data.source;

import com.linkmind.finance.data.evidence.SourceResults.Page;
import com.linkmind.finance.data.instrument.Instruments.Level;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.*;
import java.time.*;
import java.util.*;

/** Tool arguments carry research intent only. Rights, destinations, credential, budget and scope come from the server. */
record SourceRequest(List<String> subjects,String market,Level level,String dataset,List<Query.Field> fields,
                     Query.PeriodRange period, Instant asOf, KnowledgeView view, Query.Freshness freshness,
                     Query.Adjustment adjustment, boolean online, Page page) {
    static final String IDENTITY="resolve_instrument",DATA="financial_data",EVIDENCE="read_financial_evidence";
    static List<Definition> definitions(ObjectMapper json) {
        return List.of(new Definition(IDENTITY,"""
                Resolve a name, code or market-qualified ticker to dated issuer, security or listing candidates.
                Shows local evidence in this owner's original Web reply. Use alone. Never guess a market or a share class.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"required":["query","level"],"properties":{
                  "query":{"type":"string","minLength":1,"maxLength":160},
                  "level":{"type":"string","enum":["issuer","security","listing"]},
                  "market":{"type":"string","enum":["CN","HK","US","SH","SZ","BJ"]},
                  "effectiveOn":{"type":"string"},"asOf":{"type":"string"},
                  "view":{"type":"string","enum":["system","public","provider"]}}}
                """),1,false),new Definition(DATA,"""
                Display dated financial records for explicitly named public instruments. Use alone. Do not include
                holdings or query text. Online only for authorized public data when the user permits network access.
                asOf is an ISO instant and always means historical knowledge. Dates are YYYY-MM-DD.
                quote/daily use price, previousClose, volume, turnover, change or changeRate as applicable.
                income uses revenue, netIncome or parentNetIncome. balance uses assets, liabilities or equity.
                cash uses operatingCash, capitalPayments or distributionsAndInterest. fx uses rate (HKD per CNY, no subjects).
                filing uses filing, attachments or original (the last two require one SEC accession).
                Use read_financial_evidence instead for uploaded documents. Never submit URLs or file paths.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"required":["subjects","market","dataset","fields","online"],
                 "properties":{"subjects":{"type":"array","maxItems":32,"items":{"type":"string","maxLength":160}},
                  "market":{"type":"string","enum":["CN","HK","US"]},
                  "dataset":{"type":"string","enum":["quote","daily","income","balance","cash","filing","fx"]},
                  "fields":{"type":"array","minItems":1,"maxItems":12,"items":{"type":"string","maxLength":96}},
                  "online":{"type":"boolean"},"from":{"type":"string"},"end":{"type":"string"},"asOf":{"type":"string"},
                  "view":{"type":"string","enum":["system","public","provider"]},
                  "freshness":{"type":"string","enum":["latest","realtime","refresh","historical"]},
                  "session":{"type":"string","enum":["regular","pre","post","overnight"]},
                  "adjustment":{"type":"string","enum":["none","forward","backward","total_return"]},
                  "anchor":{"type":"string"},"currency":{"type":"string"},"accession":{"type":"string"},
                  "attachment":{"type":"string"}}}
                """),1,false),new Definition(EVIDENCE,"""
                Inspect an admitted local filing or the financial result selected in this owner's Web reply.
                Use alone. Optional exact field and original locator prefix. Offset is zero-based. No URLs,
                document ids, arbitrary files or source text. Do not repeat the evidence in the model conversation.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"properties":{
                 "field":{"type":"string","maxLength":128},"location":{"type":"string","maxLength":160},
                 "offset":{"type":"integer","minimum":0,"maximum":50000},"limit":{"type":"integer","minimum":1,"maximum":60}}}
                """),1,false));
    }

    static SourceRequest parse(Definition definition,JsonNode args,Instant now) {
        if (args==null || !args.isObject() || !definition.parameters().path("properties").propertyNames().containsAll(args.propertyNames()))
            throw invalid();
        String name=definition.name();
        var page=new Page(integer(args,"offset",0),integer(args,"limit",30),text(args,"field",""),text(args,"location",""));
        Instant asOf=args.has("asOf")?Instant.parse(text(args,"asOf",null)):now;
        if (asOf.isAfter(now)) throw invalid();
        var view=KnowledgeView.valueOf(upper(text(args,"view","system")));
        String market=text(args,"market","");
        if (!Set.of("","CN","HK","US","SH","SZ","BJ").contains(market)) throw invalid();
        var zone=switch(market) {
            case "US" -> ZoneId.of("America/New_York");
            case "HK" -> ZoneId.of("Asia/Hong_Kong");
            default -> ZoneId.of("Asia/Shanghai");
        };
        LocalDate today=asOf.atZone(zone).toLocalDate();
        if (EVIDENCE.equals(name) || IDENTITY.equals(name)) {
            var day=LocalDate.parse(text(args,"effectiveOn",today.toString()));
            if (day.isAfter(today)) throw invalid();
            boolean identity=IDENTITY.equals(name);
            return new SourceRequest(identity?List.of(text(args,"query",null)):List.of(),market,
                    identity?Level.valueOf(upper(text(args,"level",null))):null,null,List.of(),
                    new Query.PeriodRange(day,day),asOf,view,null,null,false,page);
        }
        if (!DATA.equals(name) || !Set.of("CN","HK","US").contains(market) || !args.path("online").isBoolean()) throw invalid();
        String dataset=text(args,"dataset",null);
        if (!Set.of("quote","daily","income","balance","cash","filing","fx").contains(dataset)) throw invalid();
        var symbols=list(args,"subjects",32,160);
        var metrics=list(args,"fields",12,96);
        boolean fx=dataset.equals("fx"),quote=dataset.equals("quote"),filing=dataset.equals("filing");
        if (symbols.isEmpty()!=fx || metrics.isEmpty() || fx && (!market.equals("HK") || !metrics.equals(List.of("rate")))) throw invalid();
        var freshness=Query.Freshness.valueOf(upper(text(args,"freshness",args.has("asOf")?"historical":"latest")));
        if ((freshness==Query.Freshness.HISTORICAL)!=args.has("asOf")
                || !quote && (args.has("session") || freshness==Query.Freshness.REALTIME)
                || quote && (args.has("from") || args.has("end"))) throw invalid();
        var end=LocalDate.parse(text(args,"end",today.toString()));
        var start=LocalDate.parse(text(args,"from",fx || quote?end.toString():end.minusYears(1).toString()));
        if (end.isAfter(today) || fx && !start.equals(end) || start.plusYears(20).isBefore(end)) throw invalid();
        var method=Query.Method.valueOf(upper(text(args,"adjustment","none")));
        var anchor=args.has("anchor")?LocalDate.parse(text(args,"anchor",null)):null;
        if (method!=Query.Method.NONE && !"daily".equals(dataset) || anchor!=null && anchor.isAfter(end)) throw invalid();
        String currency=text(args,"currency",switch(market){ case "US"->"USD"; case "HK"->"HKD"; default->"CNY"; });
        Currency.getInstance(currency);
        String session=text(args,"session",quote?"regular":"daily");
        if (quote && !Set.of("regular","pre","post","overnight").contains(session)) throw invalid();
        if (filing) {
            if (metrics.size()!=1 || !Set.of("filing","original","attachments").contains(metrics.getFirst())) throw invalid();
            if (!metrics.getFirst().equals("filing")) {
                session=text(args,"accession",null);
                if (symbols.size()!=1 || !session.matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")) throw invalid();
            } else if (args.has("accession")) throw invalid();
            if (args.has("attachment")) {
                String file=text(args,"attachment",null);
                if (!metrics.getFirst().equals("original") || !file.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,60}[.](?i:htm|html|xml|xhtml)")
                        || file.contains("..")) throw invalid();
                session+=":"+file;
            }
        } else if (args.has("accession") || args.has("attachment")) throw invalid();
        var fields=new ArrayList<Query.Field>();
        for (var metric:metrics) {
            if (!metric.matches("[A-Za-z][A-Za-z0-9_]{0,95}")) throw invalid();
            String unit=switch(metric) {
                case "price","previousClose","open","high","low","change" -> "price";
                case "volume" -> "shares";
                case "changeRate" -> "ratio";
                case "rate" -> "fx";
                case "filing","original","attachments" -> "document";
                default -> "money";
            };
            fields.add(new Query.Field(metric,"1",unit,currency,session));
        }
        return new SourceRequest(symbols,market,filing?Level.ISSUER:Level.LISTING,dataset,List.copyOf(fields),
                new Query.PeriodRange(start,end),asOf,view,freshness,new Query.Adjustment(method,anchor),
                args.path("online").asBoolean(),page);
    }

    private static String upper(String s) { return s.toUpperCase(Locale.ROOT); }
    private static String text(JsonNode args,String name,String fallback) {
        if (!args.has(name) && fallback!=null) return fallback;
        var n=args.path(name);
        if (!n.isString() || n.asString().isBlank() || n.asString().length()>160
                || n.asString().codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return n.asString().strip();
    }
    private static int integer(JsonNode args,String name,int fallback) {
        if (!args.has(name)) return fallback;
        var n=args.path(name);
        if (!n.isIntegralNumber() || !n.canConvertToInt()) throw invalid();
        return n.asInt();
    }
    private static List<String> list(JsonNode args,String name,int limit,int length) {
        var a=args.path(name);
        if (!a.isArray() || a.size()>limit) throw invalid();
        var result=new LinkedHashSet<String>();
        for (var n:a) if (!n.isString() || n.asString().isBlank() || n.asString().length()>length
                || n.asString().codePoints().anyMatch(Character::isISOControl) || !result.add(n.asString().strip())) throw invalid();
        return List.copyOf(result);
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("TOOL_ARGUMENTS"); }
}
