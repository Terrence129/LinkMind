package com.linkmind.finance.input;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateMapper.Header;
import com.linkmind.finance.result.FinanceResult;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static com.linkmind.finance.input.PrivateImport.require;

/** Files are parsed by E, off the transaction path. Sources from a provider require reviewed rights
 * for the actual bytes. A file cannot choose a provider, upgrade its own quality or claim an issuer ID. */
@Component
record PrivateFilings(FilingImport parser, EvidenceStore evidence, SourceRights rights, PrivateMapper db,
                      FinanceResult results) {
    private static final String PROVIDER="filingReview";
    private static final String VERSION="filingReview/1";
    private static final Set<Purpose> RETENTION=Set.of(Purpose.RETAIN,Purpose.REPLAY,Purpose.RETAIN_RAW,
            Purpose.RETAIN_DIGEST,Purpose.RETAIN_IDENTIFIER,Purpose.RETAIN_DERIVED);

    // Persist only the licensed, unverified candidates. This shape cannot contain original bytes or page text.
    private record Review(String format, String fingerprint, List<FilingImport.Candidate> candidates,
                          List<String> warnings) {
        @Override public String toString() { return "Review[private]"; }
    }

    record Document(FilingImport.Parsed parsed, RightsMapper.Grant source, Instant validatedAt,
                    boolean observe, UUID seriesRef) {
        @Override public String toString() { return "Document[private]"; }
    }

    Document parse(String owner, PrivateInput.Upload upload) {
        var data=upload.data();
        boolean observe=upload.purposes().contains(PrivateInput.Purpose.observe);
        boolean continuation=data.has("seriesRef");
        require(!continuation || observe);
        var fields=continuation ? Set.of("format","contentBase64","seriesRef") : Set.of("format","contentBase64");
        require(data.propertyNames().equals(fields)
                && data.path("format").isString() && data.path("contentBase64").isString());
        String format=data.get("format").asString();
        require(Set.of("json","pdf","ixbrl").contains(format));
        require(!observe || format.equals("json") && upload.retention()==PrivateInput.Retention.saved);
        try {
            UUID seriesRef=continuation ? UUID.fromString(data.get("seriesRef").asString()) : null;
            byte[] bytes=Base64.getDecoder().decode(data.get("contentBase64").asString());
            require(bytes.length>0 && bytes.length<=FilingImport.LIMIT);
            if (format.equals("json")) return new Document(parser.parseOwnedTable(bytes),null,Instant.now(),observe,seriesRef);
            // E validates the exact licensed bytes before parsing. A local import never upgrades a grant.
            var approved=parser.parseAuthorized(owner,format,bytes);
            var source=rights.db().current(owner,approved.rightsRef()).orElseThrow(PrivateImport::invalid);
            var parsed=approved.parsed();
            boolean save=upload.retention()==PrivateInput.Retention.saved;
            require(permitted(source,save,upload.purposes().contains(PrivateInput.Purpose.export)));
            if (save) require(parsed.fingerprint()!=null);
            return new Document(candidates(parsed),source,Instant.now(),false,null);
        } catch (IllegalArgumentException malformed) {
            throw PrivateImport.invalid();
        }
    }

    private boolean permitted(RightsMapper.Grant source, boolean saved, boolean export) {
        var policy=rights.policy(source);
        return "LOCAL".equals(source.protocol()) && "filing".equals(source.dataset()) && !"owner".equals(source.family())
                && policy.fields().contains("filing") && policy.permits(Purpose.READ,OWNER_WEB)
                && policy.permits(Purpose.DISPLAY,OWNER_WEB) && policy.permits(Purpose.CALCULATE,OWNER_WEB)
                && (!export || policy.permits(Purpose.EXPORT,OWNER_WEB))
                && (!saved || policy.cacheSeconds()>0 && RETENTION.stream().allMatch(p->policy.permits(p,OWNER_WEB)));
    }

    private static FilingImport.Parsed candidates(FilingImport.Parsed parsed) {
        require(Set.of("pdf","ixbrl").contains(parsed.format())
                && parsed.candidates().stream().noneMatch(c->c.quality().verified()));
        return parsed.pages().isEmpty() ? parsed : new FilingImport.Parsed(parsed.format(),parsed.fingerprint(),List.of(),
                parsed.candidates(),parsed.warnings());
    }

    /** Cache lifetime starts on receipt, not on confirmation. The source version is immutable. */
    Instant expiry(String owner, RightsMapper.Grant original, Instant received, Instant until, boolean saved, boolean export) {
        var source=rights.db().current(owner,original.id()).orElseThrow(PrivateInputs::unavailable);
        if (!source.equals(original) || !permitted(source,saved,export)) throw PrivateInputs.unavailable();
        if (source.expiresAt().isBefore(until)) until=source.expiresAt();
        if (saved) {
            long seconds=Math.min(Duration.ofDays(30).toSeconds(),rights.policy(source).cacheSeconds());
            var deadline=received.plusSeconds(seconds);
            if (deadline.isBefore(until)) until=deadline;
        }
        if (!until.isAfter(Instant.now())) throw PrivateInputs.unavailable();
        return until;
    }

    Optional<FilingImport.Parsed> review(Header h, Document temporary, boolean export) {
        var source=rights.db().current(h.owner(),h.rightsRef()).orElseThrow(PrivateInputs::unavailable);
        if (h.revokedAt()!=null || h.rightsVersion()!=source.version() || !h.expiresAt().isAfter(Instant.now()))
            throw PrivateInputs.unavailable();
        if ("owner".equals(source.family())) return Optional.empty();
        if (!permitted(source,temporary==null,export)) throw PrivateInputs.unavailable();
        if (temporary!=null) {
            if (!source.equals(temporary.source())) throw PrivateInputs.unavailable();
            return Optional.of(temporary.parsed());
        }
        if (h.expiresAt().isAfter(expiry(h.owner(),source,h.receivedAt(),h.expiresAt(),true,export)))
            throw PrivateInputs.unavailable();
        var row=results.read(h.owner(),h.id(),1,PROVIDER).filter(r->VERSION.equals(r.calcVersion())
                && h.expiresAt().equals(r.expiresAt().toInstant())).orElseThrow(PrivateInputs::unavailable);
        var review=evidence.json().readValue(row.payload(),Review.class);
        if (!rights.policy(source).fields().contains("sha256:"+review.fingerprint())) throw PrivateInputs.unavailable();
        return Optional.of(candidates(new FilingImport.Parsed(review.format(),review.fingerprint(),List.of(),
                review.candidates(),review.warnings())));
    }

    Set<String> fields(Document doc, boolean save) {
        if (!save) return Set.of("filing");
        var fields=new HashSet<String>();
        fields.add("filing");
        for (var candidate:doc.parsed().candidates()) fields.add(candidate.metric());
        return fields;
    }

    private static InformationTime times(Header h, Document doc) {
        return new InformationTime(null,null,"UTC",null,h.receivedAt(),doc.validatedAt(),true,h.confirmedAt());
    }

    private static Subject subject(Header h, UUID group) {
        // The key is always a server-generated personal input id. Never attach a table to a listed issuer.
        return new Subject(group,null,null,null,h.receivedAt().atZone(ZoneOffset.UTC).toLocalDate());
    }

    void save(Header h, Document document, UUID group) {
        if (document.source()!=null) {
            var parsed=document.parsed();
            var review=new Review(parsed.format(),parsed.fingerprint(),parsed.candidates(),parsed.warnings());
            results.append(new FinanceResult.Revision(h.owner(),h.id(),1,PROVIDER,null,VERSION,
                    evidence.json().writeValueAsString(review),h.expiresAt().atOffset(ZoneOffset.UTC)));
            return;
        }
        var rows=parser.facts(h.owner(),h.rightsRef(),h.id(),1,h.id().toString(),"1",subject(h,group),
                times(h,document),document.parsed(),h.expiresAt());
        require(!rows.isEmpty() && rows.size()==document.parsed().candidates().size());
        evidence.record(h.owner(),rows);
    }

    List<Fact> saved(String owner, UUID id, Purpose purpose) {
        return db.filing(owner,id,Instant.now(),KnowledgeView.SYSTEM.wire(),purpose.name(),OWNER_WEB).stream()
                .map(row -> evidence.json().readValue(row,Fact.class)).toList();
    }

    /** Only a confirmed owner-authored table can supply temporary quantities. Its per-field labels
     * and candidate locations stay in the session, including the unverified quality from E. */
    List<Fact> temporary(Header h, Document document) {
        if (document.source()!=null || !"json".equals(document.parsed().format())) return List.of();
        var result=new ArrayList<Fact>();
        for (var c:document.parsed().candidates()) {
            var ref=new FactRef(h.id(),1,"row/"+result.size(),"filing/1");
            var evidence=new Fact.Provenance("owner",h.id().toString(),"1",c.locator(),c.excerpt(),null,"json/1",null);
            require(!c.quality().verified());
            result.add(new Fact(ref,subject(h,h.id()),"local",c.metric(),c.taxonomy(),c.taxonomyVersion(),c.scope(),
                    c.attribution(),c.comparabilityId(),c.dimensions(),c.period(),c.raw(),c.value(),null,c.unit(),
                    c.currency(),c.scale(),c.sign(),c.decimals(),List.of(),times(h,document),evidence,c.quality(),
                    h.rightsRef(),h.rightsVersion(),h.expiresAt(),0L,List.of(),List.of()));
        }
        return List.copyOf(result);
    }
}
