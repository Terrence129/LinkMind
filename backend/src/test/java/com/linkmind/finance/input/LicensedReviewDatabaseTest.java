package com.linkmind.finance.input;

import com.linkmind.Sha256;
import com.linkmind.finance.data.source.Access;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.RightsMapper;
import com.linkmind.finance.data.source.SourceRights;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

import static com.linkmind.finance.input.PrivateImport.JSON;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_DB_PORT",matches="[1-9][0-9]{3,4}")
class LicensedReviewDatabaseTest extends PrivateInputFixture {
    private static final Set<Purpose> SAVE=Set.of(Purpose.READ,Purpose.CALCULATE,Purpose.DISPLAY,Purpose.RETAIN,
            Purpose.RETAIN_DIGEST,Purpose.RETAIN_RAW,Purpose.RETAIN_IDENTIFIER,Purpose.RETAIN_DERIVED,Purpose.REPLAY);

    private static byte[] xml() {
        return """
                <html xmlns:ix="http://www.xbrl.org/2013/inlineXBRL" xmlns:xbrli="http://www.xbrl.org/2003/instance"
                  xmlns:iso4217="http://www.xbrl.org/2003/iso4217" xmlns:synthetic="urn:fixture">
                  <xbrli:context id="c">
                    <xbrli:entity><xbrli:identifier scheme="urn:test">%s</xbrli:identifier></xbrli:entity>
                    <xbrli:period><xbrli:instant>2026-01-01</xbrli:instant></xbrli:period>
                  </xbrli:context>
                  <xbrli:unit id="u"><xbrli:measure>iso4217:USD</xbrli:measure></xbrli:unit>
                  <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:Balance">1234</ix:nonFraction>
                </html>
                """.formatted(UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] pdf() throws Exception {
        var bytes=new ByteArrayOutputStream();
        try (var doc=new PDDocument()) {
            var page=new PDPage();
            doc.addPage(page);
            try (var content=new PDPageContentStream(doc,page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                content.newLineAtOffset(100,500);
                content.showText("Operating cash 1234");
                content.newLineAtOffset(0,-20);
                content.showText("probe-secret");
                content.endText();
            }
            doc.save(bytes);
        }
        return bytes.toByteArray();
    }

    private String envelope(String format, byte[] bytes, boolean saved, boolean export) {
        return JSON.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing",
                "retention",saved?"saved":"memory","purposes",export ? List.of("display","calculate","export")
                        : List.of("display","calculate"),
                "data",Map.of("format",format,"contentBase64",Base64.getEncoder().encodeToString(bytes))));
    }

    private SourceRights rights() { return context.getBean(SourceRights.class); }

    private UUID grant(byte[] bytes, Set<Purpose> purposes, int cache) {
        var permissions=new EnumMap<Purpose,Map<String,SourceRights.Decision>>(Purpose.class);
        for (var purpose:purposes) permissions.put(purpose,Map.of(Access.OWNER_WEB,SourceRights.Decision.ALLOW));
        var policy=new SourceRights.Policy(Set.of("filing","sha256:"+Sha256.hex(bytes)),permissions,
                "fixture","synthetic",0L,null,0,0,0,-1,cache);
        var id=UUID.randomUUID();
        var now=Instant.now();
        rights().db().insert(new RightsMapper.Grant(owner,id,2,"fixture","LOCAL","US","filing","local","synthetic",
                null,null,now.minusSeconds(1),now.plusSeconds(3600),JSON.writeValueAsString(policy)));
        return id;
    }

    @Test void licensedFilesSaveOnlyUnverifiedCandidatesAndExportWithBothPermissions() throws Exception {
        for (String format:List.of("pdf","ixbrl")) {
            byte[] bytes=format.equals("pdf") ? pdf() : xml();
            var allow=EnumSet.copyOf(SAVE);
            allow.add(Purpose.EXPORT);
            UUID source=grant(bytes,allow,300);
            UUID ref=upload(envelope(format,bytes,true,true));
            assertEquals(0,count(ref,"finance_result","result_id"));
            confirm(ref);
            assertThrows(ResponseStatusException.class,() -> inputs.review(owner,conversation,ref,null,"display"));
            var scope=bind(ref);
            var material=inputs.bound(scope).getFirst();
            assertEquals(source,material.rightsRef());
            assertTrue(material.saved() && material.exportAllowed());
            assertFalse(material.expiresAt().isAfter(material.confirmedAt().plusSeconds(300)));
            var parsed=inputs.review(owner,conversation,ref,null,"display").orElseThrow();
            assertEquals(parsed,inputs.review(owner,conversation,ref,null,"export").orElseThrow());
            assertEquals(format,parsed.format());
            assertTrue(parsed.pages().isEmpty());
            assertEquals("1234",parsed.candidates().getFirst().value());
            assertTrue(parsed.candidates().stream().noneMatch(c->c.quality().verified()));
            assertTrue(inputs.facts(scope).isEmpty());
            assertEquals(0,count(ref,"finance_document","id"));
            assertEquals(0,count(ref,"finance_fact","document_id"));
            String stored=sql.queryForObject("SELECT payload::text FROM finance_result WHERE result_id=? AND provider='filingReview'",
                    String.class,ref);
            assertFalse(JSON.readTree(stored).has("pages"));
            assertFalse(stored.contains("probe-secret") || stored.contains(Base64.getEncoder().encodeToString(bytes)));
            assertThrows(ResponseStatusException.class,() -> inputs.review(owner,UUID.randomUUID(),ref,null,"display"));
            assertThrows(ResponseStatusException.class,() -> inputs.review(owner,conversation,ref,null,"model"));
            send(stranger,"GET",path+"/"+ref,"",404);
            send(first,"DELETE",path+"/"+ref,"",200);
            assertEquals(0,count(ref,"finance_result","result_id"));
            assertTrue(rights().db().current(owner,source).isPresent());
            assertThrows(ResponseStatusException.class,() -> inputs.review(owner,conversation,ref,null,"display"));
            end();
        }
    }

    @Test void retentionRequiresEveryPurposePositiveCacheAndLiveGrantAtConfirmation() throws Exception {
        for (var withheld:SAVE) {
            var bytes=xml();
            var allow=EnumSet.copyOf(SAVE);
            allow.remove(withheld);
            grant(bytes,allow,300);
            send(first,"POST",path,envelope("ixbrl",bytes,true,false),422);
        }
        var bytes=xml();
        grant(bytes,SAVE,0);
        send(first,"POST",path,envelope("ixbrl",bytes,true,false),422);
        var licensed=xml();
        var source=grant(licensed,SAVE,300);
        send(first,"POST",path,envelope("ixbrl",licensed,true,true),422);
        send(first,"POST",path,envelope("ixbrl",licensed,false,true),422);
        var ref=upload(envelope("ixbrl",licensed,true,false));
        assertTrue(rights().revoke(owner,source,2));
        send(first,"POST",path+"/"+ref+"/confirm",JSON.writeValueAsString(new PrivateInput.Confirm(UUID.randomUUID(),1)),404);
        assertEquals(0,count(ref,"finance_private_input","id"));
        assertEquals(0,count(ref,"finance_result","result_id"));
        send(first,"DELETE",path+"/"+ref,"",200);
    }

    @Test void providerExportDoesNotOverrideOwnerAndRevokingOneCopyLeavesTheOther() throws Exception {
        var bytes=xml();
        var allow=EnumSet.copyOf(SAVE);
        allow.add(Purpose.EXPORT);
        var source=grant(bytes,allow,300);
        var one=upload(envelope("ixbrl",bytes,true,false));
        confirm(one);
        bind(one);
        assertThrows(ResponseStatusException.class,() -> inputs.read(owner,conversation,one,null,"export"));
        assertThrows(ResponseStatusException.class,() -> inputs.review(owner,conversation,one,null,"export"));
        end();
        var two=upload(envelope("ixbrl",bytes,true,true));
        confirm(two);
        bind(two);
        send(first,"DELETE",path+"/"+one,"",200);
        assertTrue(inputs.review(owner,conversation,two,null,"export").isPresent());
        assertTrue(rights().revoke(owner,source,2));
        assertThrows(ResponseStatusException.class,() -> inputs.review(owner,conversation,two,null,"display"));
        inputs.expire();
        assertEquals(0,count(two,"finance_result","result_id"));
    }

    @Test void memoryOnlyReviewCanExportButNeverPersists() throws Exception {
        var bytes=xml();
        var grant=grant(bytes,Set.of(Purpose.READ,Purpose.CALCULATE,Purpose.DISPLAY,Purpose.EXPORT),0);
        var ref=upload(envelope("ixbrl",bytes,false,true));
        confirm(ref);
        bind(ref);
        var parsed=inputs.review(owner,conversation,ref,null,"export").orElseThrow();
        assertNull(parsed.fingerprint());
        assertTrue(parsed.pages().isEmpty());
        assertEquals(0,count(ref,"finance_result","result_id"));
        assertThrows(ResponseStatusException.class,() -> inputs.review(owner,conversation,ref,"different","display"));
        send(first,"DELETE",path+"/"+ref,"",200);
        assertTrue(rights().db().current(owner,grant).isPresent());
    }
}
