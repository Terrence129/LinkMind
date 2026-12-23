package com.linkmind.finance.input;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateMapper.Header;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;
import static com.linkmind.finance.input.PrivateImport.require;

/** Files are parsed by E, off the transaction path. Sources from a provider require reviewed rights
 * for the actual bytes. A file cannot choose a provider, upgrade its own quality or claim an issuer ID. */
@Component
record PrivateFilings(FilingImport parser, EvidenceStore evidence, SourceRights rights, PrivateMapper db) {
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
            // Page and XBRL candidates lack verified scope and entity mapping. Never save them as confirmed
            // accounting facts. A matching license allows inspection during this login only.
            require(upload.retention()==PrivateInput.Retention.memory
                    && !upload.purposes().contains(PrivateInput.Purpose.export));
            var approved=parser.parseAuthorized(owner,format,bytes);
            var source=rights.db().current(owner,approved.rightsRef()).orElseThrow(PrivateImport::invalid);
            return new Document(approved.parsed(),source,Instant.now(),false,null);
        } catch (IllegalArgumentException malformed) {
            throw PrivateImport.invalid();
        }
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
