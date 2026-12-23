package com.linkmind.finance.input;

import com.linkmind.finance.input.PrivateInput.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PrivateImportTest {
    static final Instant NOW = Instant.parse("2026-06-10T02:05:00Z");
    static final UUID REF = UUID.randomUUID();
    static final String TICK = """
            {"source":"probe-secret","observedAt":"2026-06-10T10:00:00+08:00",
             "receivedAt":"2026-06-10T10:00:00+08:00","zone":"Asia/Hong_Kong","session":"regular","delayStatus":"snapshot"}""";
    static final String ROW = """
            {"positionId":"00000000-0000-0000-0000-000000000002","kind":"security",
             "instrument":"00000000-0000-0000-0000-000000000003","market":"XHKG","currency":"HKD",
             "quantity":"10.000000001","corporateActionBasis":"2026-05-01T10:00:00+08:00"}""";
    static final String UPLOAD = """
            {"operationId":"00000000-0000-0000-0000-000000000001","kind":"portfolio","retention":"memory",
             "purposes":["calculate","display"],"data":{"asOf":"2026-06-10T10:00:00+08:00","baseCurrency":"CNY",
             "positions":[%s,{"positionId":"00000000-0000-0000-0000-000000000004","kind":"cash","currency":"CNY","cash":"1000"}],
             "quotes":[{"instrument":"00000000-0000-0000-0000-000000000003","currency":"HKD","price":"100","multiplier":"1",
             "corporateActionBasis":"2026-05-01T10:00:00+08:00","tick":%s}],
             "fx":[{"from":"HKD","to":"CNY","rate":"0.9000000000000000001","tick":%s}]}}""".formatted(ROW,TICK,TICK);

    static Upload parse(String text) {
        return PrivateImport.request(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), Upload.class);
    }

    @Test void nestedSnapshotPreservesUnitsAndDecimalPrecision() {
        var input = parse(UPLOAD);
        var parsed = PrivateImport.positions(input,REF,NOW);
        assertEquals(REF,parsed.portfolio().portfolioVersion());
        assertEquals(new BigDecimal("10.000000001"),parsed.portfolio().positions().getFirst().quantity());
        assertEquals(new BigDecimal("0.9000000000000000001"),parsed.market().fx().getFirst().rate());
        assertEquals(Instant.parse("2026-06-10T02:00:00Z"),parsed.market().asOf());
        assertFalse((parsed.toString()+input).contains("probe-secret"));
        assertEquals(PrivateImport.fingerprint(input),
                PrivateImport.fingerprint(parse(UPLOAD.replace("\"calculate\",\"display\"","\"display\",\"calculate\""))));
        assertNotEquals(PrivateImport.fingerprint(input),
                PrivateImport.fingerprint(parse(UPLOAD.replace("10.000000001","11"))));
    }

    private void rejects(String text) {
        var failure = assertThrows(ResponseStatusException.class,() -> PrivateImport.positions(parse(text), REF, NOW));
        assertEquals(422,failure.getStatusCode().value());
        assertNull(failure.getCause());
        assertFalse(failure.toString().contains("probe-secret"));
    }

    @Test void duplicateNumericalFutureAndInconsistentRowsCannotBeConfirmed() {
        rejects(UPLOAD.replace(ROW,ROW+","+ROW));
        rejects(UPLOAD.replace("\"quantity\":\"10.000000001\"","\"quantity\":10.000000001"));
        rejects(UPLOAD.replace("10.000000001","1e5000"));
        rejects(UPLOAD.replace("\"multiplier\":\"1\"","\"multiplier\":null"));
        rejects(UPLOAD.replace("\"market\":\"XHKG\",",""));
        rejects(UPLOAD.replace("10:00:00","10:06:00"));
        rejects(UPLOAD.replace("snapshot","realtime"));
        rejects(UPLOAD.replace("0.9000000000000000001","0"));
        rejects(UPLOAD.replace("\"cash\":\"1000\"","\"cash\":\"1000\",\"quantity\":\"1\""));
        rejects(UPLOAD.replace("\"price\":\"100\"","\"price\":\"100\",\"price\":\"1\""));
        rejects(UPLOAD.replace("\"price\"","\"secret\":\"probe-secret\",\"price\""));
    }

    @Test void noConsentNoExtraPurposeNoFilenameOrExternalLookup() {
        rejects(UPLOAD.replace("\"display\"","\"model\""));
        rejects(UPLOAD.replace("\"calculate\",",""));
        rejects(UPLOAD.replace("\"data\":","\"filename\":\"probe-secret\",\"data\":"));
        rejects(UPLOAD.replace("\"data\":{","\"data\":{\"url\":\"https://example.invalid/\","));
        rejects(UPLOAD+" {}");
        rejects(UPLOAD.replace("\"kind\":\"portfolio\"","\"kind\":1"));
    }
}
