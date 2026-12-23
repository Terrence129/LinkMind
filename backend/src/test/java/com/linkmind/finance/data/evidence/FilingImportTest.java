package com.linkmind.finance.data.evidence;

import com.linkmind.finance.data.source.*;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static com.linkmind.finance.data.evidence.Quality.*;
import static com.linkmind.finance.data.source.KnowledgeView.*;
import static org.junit.jupiter.api.Assertions.*;

class FilingImportTest {
    private static final String SOURCE="""
            <html xmlns:ix="http://www.xbrl.org/2013/inlineXBRL" xmlns:xbrli="http://www.xbrl.org/2003/instance"
              xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:iso4217="http://www.xbrl.org/2003/iso4217"
              xmlns:ixt="http://www.xbrl.org/inlineXBRL/transformation/2020-02-12"
              xmlns:synthetic="urn:fixture" xmlns:xbrldi="http://xbrl.org/2006/xbrldi">
              <xbrli:context id="c">
                <xbrli:entity><xbrli:identifier scheme="urn:test">test</xbrli:identifier>
                <xbrli:segment><xbrldi:explicitMember dimension="synthetic:Region">synthetic:East</xbrldi:explicitMember></xbrli:segment>
                </xbrli:entity>
                <xbrli:period><xbrli:startDate>2025-09-21</xbrli:startDate><xbrli:endDate>2026-09-26</xbrli:endDate></xbrli:period>
              </xbrli:context>
              <xbrli:unit id="u"><xbrli:measure>iso4217:USD</xbrli:measure></xbrli:unit>
              <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:CustomSales" decimals="-3" scale="3" sign="-"
                  format="ixt:num-dot-decimal" continuedAt="tail">1,<ix:exclude>note</ix:exclude></ix:nonFraction>
              <ix:continuation id="tail">234</ix:continuation>
              <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:CustomSales">120</ix:nonFraction>
              <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:Balance" xsi:nil="true"/>
              <ix:nonFraction contextRef="c" unitRef="u" name="synthetic:Revenue" format="ixt:num-comma-decimal">1.234,5</ix:nonFraction>
            </html>
            """;
    private FilingImport.Parsed parse(String s) {
        return FilingImport.extract("ixbrl",s.getBytes(StandardCharsets.UTF_8),false);
    }

    @Test void untrustedExtensionCarriesFullLocationDimensionsAndDuration() {
        var result=parse(SOURCE);
        assertNull(result.fingerprint());
        var rows=result.candidates();
        var row=rows.getFirst();
        assertEquals("CustomSales",row.metric());
        assertEquals("-1234000",row.value());
        assertEquals(-3,row.decimals());
        assertEquals("USD",row.currency());
        assertEquals("urn:fixture#East",row.dimensions().get("urn:fixture#Region"));
        assertEquals(53,row.period().weeks());
        assertEquals(LocalDate.of(2026,9,26),row.period().end());
        assertEquals("fact/0/context/c/unit/u",row.locator());
        assertTrue(row.quality().flags().containsAll(Set.of(Flag.UNVERIFIED,Flag.CONFLICT)));
        assertEquals(Presence.MISSING,rows.get(2).quality().presence());
        assertNull(rows.get(2).value());
        assertEquals("1234.5",rows.get(3).value());
    }

    @Test void rejectsUnsafeDocumentsAndLeavesUnknownFormatsUnverified() {
        for (String input : List.of("<!DOCTYPE html [<!ENTITY x SYSTEM 'https://example.invalid/'>]>"+SOURCE,
                SOURCE.replace("id=\"tail\"","id=\"tail\" continuedAt=\"tail\""),
                SOURCE.replace("</html>","<script>run()</script></html>"),
                SOURCE.replace("id=\"tail\"","id=\"c\"")))
            assertThrows(IllegalArgumentException.class,()->parse(input));
        assertEquals(Presence.UNSUPPORTED,parse(SOURCE.replace("ixt:num-dot-decimal","ixt:unsupported"))
                .candidates().getFirst().quality().presence());
        assertThrows(IllegalArgumentException.class,()->FilingImport.extract("pdf",new byte[20],true));
        assertThrows(IllegalArgumentException.class,()->FilingImport.extract("pdf",new byte[FilingImport.LIMIT+1],true));
        assertThrows(IllegalArgumentException.class,()->FilingImport.extract("pdf","%PDF-bad".getBytes(),true));
    }

    @Test void textPdfIsPageLocatedOnlyAndCannotSelfCertify() throws Exception {
        var bytes=new ByteArrayOutputStream();
        try (var doc=new PDDocument()) {
            var page=new PDPage();
            doc.addPage(page);
            try (var content=new PDPageContentStream(doc,page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),12);
                content.newLineAtOffset(100,500);
                content.showText("Operating cash (1,234) 0 --");
                content.endText();
            }
            doc.save(bytes);
        }
        var parsed=FilingImport.extract("pdf",bytes.toByteArray(),true);
        assertEquals(1,parsed.pages().size());
        assertEquals("-1234",parsed.candidates().getFirst().value());
        assertEquals("p1/row1/col1",parsed.candidates().getFirst().locator());
        assertEquals("0",parsed.candidates().get(1).value());
        assertEquals(Presence.UNKNOWN,parsed.candidates().get(2).quality().presence());
        assertTrue(parsed.candidates().stream().noneMatch(c->c.quality().verified()));
    }

    @Test void tableNormalizesOnlyDeclaredUnitsAndKeepsARealZero() {
        var json=new ObjectMapper();
        var fact=json.readTree(getClass().getResourceAsStream("/finance/data/valid.json")).get("fact");
        var row=json.createObjectNode();
        for (var key : List.of("metric","raw","unit","currency","scale","sign","decimals","period","taxonomy",
                "taxonomyVersion","scope","attribution","comparabilityId","dimensions")) row.set(key,fact.get(key));
        row.put("locator","sheet/row1").put("excerpt","合并现金流 万元");
        var root=json.createObjectNode();
        root.putArray("rows").add(row);
        for (String raw: List.of("(12)","0","--")) {
            row.put("raw",raw);
            var result=FilingImport.extract("json",json.writeValueAsBytes(root),false).candidates().getFirst();
            assertEquals(switch (raw) {case "(12)" -> "-120000"; case "0" -> "0"; default -> null;},result.value());
            assertFalse(result.quality().verified());
        }
        row.put("value","1200");
        assertThrows(IllegalArgumentException.class,()->FilingImport.extract("json",json.writeValueAsBytes(root),true));
        assertThrows(IllegalArgumentException.class,()->FilingImport.number("1,2"));
    }

    @Test void datesAndPrivateInputsAreConservative() {
        Instant t=Instant.parse("2026-03-09T04:00:00Z");
        var day=new InformationTime(null,LocalDate.parse("2026-03-08"),"America/New_York",null,t,t,false,null);
        assertFalse(day.visible(t.minusNanos(1),PUBLIC));
        assertTrue(day.visible(t,PUBLIC));
        assertFalse(day.visible(t,PROVIDER));
        var local=new InformationTime(t,null,"UTC",t,t,t,true,t.plusSeconds(5));
        assertFalse(local.visible(t.plusSeconds(4),SYSTEM));
        assertTrue(local.visible(t.plusSeconds(5),SYSTEM));
        assertFalse(local.visible(t.plusSeconds(5),PUBLIC));
        assertFalse(local.visible(t.plusSeconds(5),PROVIDER));
    }
}
