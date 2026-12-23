package com.linkmind.finance.data.evidence;

import com.linkmind.Sha256;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;

/** H owns upload, session, expiry and explicit confirmation. Never accept a user assertion as a vendor license. */
@Component
public final class FilingImport {
    private final SourceRights rights;

    public FilingImport(SourceRights rights) { this.rights=rights; }

    // A licensed LOCAL grant addresses exactly one byte sequence. H alone owns the lifetime of its parsed
    // object. The weak index never keeps an upload alive, and is consulted only after H admits that input.
    private final Map<UUID,List<WeakReference<Parsed>>> documents=new HashMap<>();

    private synchronized void index(UUID grant,Parsed parsed) {
        documents.values().removeIf(refs->{ refs.removeIf(ref->ref.get()==null); return refs.isEmpty(); });
        documents.computeIfAbsent(grant,ignored->new ArrayList<>()).add(new WeakReference<>(parsed));
    }

    Optional<Parsed> review(String owner,UUID id) {
        var grant=rights.db().current(owner,id).orElseThrow(FilingImport::denied);
        if ("owner".equals(grant.family())) return Optional.empty();
        var p=rights.policy(grant);
        if (!"LOCAL".equals(grant.protocol()) || !"filing".equals(grant.dataset())
                || !p.permits(Purpose.DISPLAY,OWNER_WEB) || !p.permits(Purpose.CALCULATE,OWNER_WEB)
                || !p.permits(Purpose.READ,OWNER_WEB)) throw denied();
        synchronized (this) {
            return documents.getOrDefault(id,List.of()).stream().map(WeakReference::get).filter(Objects::nonNull).findFirst();
        }
    }

    public static final int LIMIT = 12*1024*1024;
    static final int ROWS = 4096;
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder().streamReadConstraints(
            StreamReadConstraints.builder().maxDocumentLength(LIMIT).maxNumberLength(50).maxNameLength(128)
                    .maxStringLength(4096).maxNestingDepth(12).maxTokenCount(300_000).build()).build())
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT).build();
    private static final Pattern NUMBER = Pattern.compile("(?<![0-9.])(?:[(][-0-9,.]+[)]|-?[0-9][0-9,]*(?:[.][0-9]+)?%?|--)(?![0-9.])");

    public record Candidate(String metric, String raw, String value, String unit, String currency,
                            String scale, String sign, Integer decimals, Fact.Period period,
                            String taxonomy, String taxonomyVersion, String scope, String attribution,
                            String comparabilityId, Map<String,String> dimensions, String locator,
                            String excerpt, Quality quality) {
        public Candidate {
            dimensions=Map.copyOf(dimensions);
            if (value!=null) Fact.decimal(value);
            if (locator==null || locator.isBlank() || locator.length()>1024 || excerpt!=null && excerpt.length()>2048
                    || metric==null || metric.isBlank() || metric.length()>256 || quality==null)
                throw new IllegalArgumentException("bad_candidate");
        }
        @Override public String toString() { return "Candidate[restricted]"; }
    }

    public record Parsed(String format, String fingerprint, List<String> pages, List<Candidate> candidates,
                         List<String> warnings) {
        public Parsed {
            pages=List.copyOf(pages);
            candidates=List.copyOf(candidates);
            warnings=List.copyOf(warnings);
        }
        @Override public String toString() { return "Parsed[restricted]"; }
    }

    public record Authorized(UUID rightsRef,Parsed parsed) {
        @Override public String toString() { return "Authorized[restricted]"; }
    }

    /** H may use this only for a personally authored structured table, never a publication or PDF. */
    public Parsed parseOwnedTable(byte[] bytes) { return extract("json",bytes,false); }

    /** H calls outside the conversation transaction after owner/session verification.
     * With no source selector, identify the exact reviewed file by its allowlisted digest before any parsing.
     * A licensed file keeps its own source grant in addition to H's session and input authorization. */
    public Authorized parseAuthorized(String owner,String format,byte[] bytes) {
        if (bytes==null || bytes.length==0 || bytes.length>LIMIT) throw new IllegalArgumentException("filing_size");
        if (!Set.of("pdf","ixbrl","json").contains(format)) throw denied();
        var candidates=rights.db().filingSources(owner);
        if (candidates.size()>64) throw denied();
        String digest="sha256:"+Sha256.hex(bytes);
        var matches=candidates.stream().filter(g->rights.policy(g).fields().contains(digest)).toList();
        if (matches.size()!=1) throw denied();
        UUID ref=matches.getFirst().id();
        if (rights.policy(matches.getFirst()).fields().stream().filter(f->f.startsWith("sha256:")).count()!=1)
            throw denied();
        var parsed=parse(owner,ref,format,bytes);
        index(ref,parsed);
        return new Authorized(ref,parsed);
    }

    /** Requires a reviewed filing source. A self-created, typed table is the only owner-authored format. */
    private Parsed parse(String owner, UUID rightsRef, String format, byte[] bytes) {
        var source=rights.db().current(owner,rightsRef).orElseThrow(FilingImport::denied);
        var p=rights.policy(source);
        if (!"LOCAL".equals(source.protocol()) || !"filing".equals(source.dataset()) || !p.permits(Purpose.READ,OWNER_WEB)
                || !p.permits(Purpose.CALCULATE,OWNER_WEB) || !p.permits(Purpose.DISPLAY,OWNER_WEB)
                || !p.fields().contains("filing") || "owner".equals(source.family())
                || !p.fields().contains("sha256:"+Sha256.hex(bytes))
                || Set.of("hkexnews","hkexnews.hk","hkex-download").contains(source.family().toLowerCase(Locale.ROOT)))
            throw denied();
        var parsed=extract(format,bytes,p.permits(Purpose.RETAIN_DIGEST,OWNER_WEB));
        if (rights.db().current(owner,rightsRef).isEmpty()) throw denied();
        return parsed;
    }

    /** Only the EDGAR reader calls this with bytes from an allowlisted accession. No URL fetching here. */
    public Parsed sec(Access access,byte[] bytes) {
        var fields=Set.of("filing","original");
        var grant=rights.current(access,fields).orElseThrow(FilingImport::denied);
        var policy=rights.policy(grant);
        if (!"sec".equals(grant.family()) || !"filing".equals(grant.dataset()) || !"REST".equals(grant.protocol())
                || !policy.permits(Purpose.CALCULATE,OWNER_WEB) || !policy.permits(Purpose.DISPLAY,OWNER_WEB)) throw denied();
        var parsed=extract("ixbrl",bytes,false);
        if (rights.current(access,fields).isEmpty()) throw denied();
        return parsed;
    }

    private static IllegalArgumentException denied() { return new IllegalArgumentException("manual_review_only"); }

    static Parsed extract(String format, byte[] bytes, boolean digest) {
        if (bytes==null || bytes.length==0 || bytes.length>LIMIT) throw new IllegalArgumentException("filing_size");
        String fingerprint=digest?Sha256.hex(bytes):null;
        try {
            return switch(format) {
                case "pdf" -> pdf(bytes,fingerprint);
                case "ixbrl" -> new Parsed(format,fingerprint,List.of(),InlineFacts.read(bytes),
                        List.of("verify_entity_taxonomy_and_scope"));
                case "json" -> new Parsed(format,fingerprint,List.of(),table(bytes),List.of("supplied_table"));
                default -> throw new IllegalArgumentException("filing_format");
            };
        } catch (Exception malformed) {
            if (malformed instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("invalid_or_unsupported_filing");
        }
    }

    /** A supplied table cannot assert its own quality, calculated value, rev, rights, receipt or information time. */
    record Row(String metric, String raw, String unit, String currency, String scale, String sign, Integer decimals,
               Fact.Period period, String taxonomy, String taxonomyVersion, String scope, String attribution,
               String comparabilityId, Map<String,String> dimensions, String locator, String excerpt) {}

    private static List<Candidate> table(byte[] bytes) {
        var data=JSON.readTree(bytes);
        if (!data.isObject() || data.size()!=1 || !data.path("rows").isArray() || data.get("rows").isEmpty()
                || data.get("rows").size()>ROWS) throw new IllegalArgumentException();
        var result=new ArrayList<Candidate>();
        var seen=new HashSet<List<?>>();
        for (var row : data.get("rows")) {
            for (var key : List.of("metric","raw","unit","currency","scale","sign","scope","attribution",
                    "taxonomy","taxonomyVersion","locator"))
                if (!row.path(key).isString() || row.path(key).asString().isBlank()) throw new IllegalArgumentException();
            var r=JSON.treeToValue(row,Row.class);
            if (!Set.of("reported","outflow","inflow").contains(r.sign) || Fact.decimal(r.scale).signum()<=0
                    || r.period==null || !seen.add(List.of(r.locator,r.metric,r.period,r.dimensions)))
                throw new IllegalArgumentException();
            if (!"N/A".equals(r.currency)) Currency.getInstance(r.currency);
            String value=null;
            Quality quality;
            if (Set.of("--","—","N/A").contains(r.raw)) quality=Quality.gap(Quality.Presence.MISSING,"not_reported");
            else {
                var number=number(r.raw);
                if (r.raw.endsWith("%") && !"ratio".equals(r.unit)) throw new IllegalArgumentException();
                value=number.multiply(Fact.decimal(r.scale)).toPlainString();
                quality=Quality.available().with(Quality.Flag.UNVERIFIED,"supplied_table");
            }
            result.add(new Candidate(r.metric,r.raw,value,r.unit,r.currency,r.scale,r.sign,r.decimals,r.period,
                    r.taxonomy,r.taxonomyVersion,r.scope,r.attribution,r.comparabilityId,r.dimensions,r.locator,r.excerpt,quality));
        }
        return result;
    }

    static BigDecimal number(String value) {
        var n=value.strip();
        boolean parentheses=n.startsWith("(") && n.endsWith(")");
        if (parentheses) n=n.substring(1,n.length()-1);
        boolean percent=n.endsWith("%");
        if (percent) n=n.substring(0,n.length()-1);
        if (n.length()>64 || n.contains(",") && !n.matches("-?[0-9]{1,3}(,[0-9]{3})+([.][0-9]+)?")
                || parentheses && n.startsWith("-")) throw new IllegalArgumentException();
        var decimal=Fact.decimal(n.replace(",",""));
        if (percent) decimal=decimal.movePointLeft(2);
        return parentheses?decimal.negate():decimal;
    }

    private static Parsed pdf(byte[] bytes,String digest) throws Exception {
        if (!new String(bytes,0,Math.min(5,bytes.length),StandardCharsets.US_ASCII).equals("%PDF-"))
            throw new IllegalArgumentException();
        var pages=PdfPages.read(bytes);
        var candidates=new ArrayList<Candidate>();
        var warnings=new LinkedHashSet<String>();
        warnings.add("verify_original_page_headers_units_and_dates");
        int p=0;
        for (var text:pages) {
            p++;
            if (text.isBlank()) warnings.add("page_without_text");
            var lines=text.split("\\R");
            for (int row=0;row<lines.length;row++) {
                var line=lines[row].strip();
                if (line.length()>640) { warnings.add("line_too_long"); continue; }
                var matcher=NUMBER.matcher(line);
                int column=0;
                String label=null;
                while (matcher.find()) {
                    if (label==null) label=line.substring(0,matcher.start()).strip();
                    if (label.isBlank() || label.length()>180) break;
                    String raw=matcher.group();
                    String value=null;
                    if (!raw.equals("--")) {
                        try { value=number(raw).toPlainString(); }
                        catch (IllegalArgumentException malformed) { warnings.add("ambiguous_column"); }
                    }
                    String locator="p"+p+"/row"+(row+1)+"/col"+(++column);
                    Quality quality=value==null?Quality.gap(Quality.Presence.UNKNOWN,"no_confirmed_number"):
                            Quality.available().with(Quality.Flag.UNVERIFIED,"verify_original_page");
                    String excerpt=String.join("\n",Arrays.copyOfRange(lines,Math.max(0,row-2),row+1));
                    if (excerpt.length()>2048) excerpt=line;
                    candidates.add(new Candidate(label,raw,value,null,null,null,"reported",null,null,
                            null,null,null,null,null,Map.of(),locator,excerpt,quality));
                    if (candidates.size()>=ROWS) {
                        warnings.add("candidate_limit");
                        return new Parsed("pdf",digest,pages,candidates,List.copyOf(warnings));
                    }
                }
            }
        }
        return new Parsed("pdf",digest,pages,candidates,List.copyOf(warnings));
    }

    /** Materialize only in the confirmed input binding. A candidate never becomes audited by being saved. */
    public List<Fact> facts(String owner, UUID rightsRef, UUID document, int revision, String externalDocId,
                            String sourceVersion, Subject subject, InformationTime time, Parsed parsed, Instant expiresAt) {
        var grant=rights.db().current(owner,rightsRef).orElseThrow(FilingImport::denied);
        if (!time.privateImport() || time.confirmedAt()==null || !"filing".equals(grant.dataset())
                || !"LOCAL".equals(grant.protocol()) || !"owner".equals(grant.family()) || !"json".equals(parsed.format())
                || !rights.permits(owner,rightsRef,grant.version(),"filing",Purpose.CALCULATE,OWNER_WEB)) throw denied();
        var rows=new ArrayList<Fact>();
        for (var c:parsed.candidates) {
            if (c.period==null || c.scope==null || c.unit==null || c.attribution==null || c.taxonomyVersion==null
                    || !rights.policy(grant).fields().contains(c.metric)) continue;
            String key=Sha256.hex(JSON.writeValueAsBytes(List.of(c.metric,c.locator,new TreeMap<>(c.dimensions),c.period,c.scope)));
            var ref=new FactRef(document,revision,key,"filing/1");
            var evidence=new Fact.Provenance(grant.family(),externalDocId,sourceVersion,c.locator,c.excerpt,
                    parsed.fingerprint,parsed.format+"/1",null);
            rows.add(new Fact(ref,subject,grant.market(),c.metric,c.taxonomy,c.taxonomyVersion,c.scope,c.attribution,
                    c.comparabilityId,c.dimensions,c.period,c.raw,c.value,null,c.unit,c.currency,c.scale,c.sign,c.decimals,
                    List.of(),time,evidence,c.quality,rightsRef,grant.version(),expiresAt,0L,List.of(),List.of()));
        }
        return List.copyOf(rows);
    }
}
