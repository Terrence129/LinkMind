package com.linkmind.finance.data.evidence;

import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DataContractsTest {
    private final ObjectMapper json = new ObjectMapper();

    private Fact evidence(String family,String file,String fingerprint,String units,int precision,String currency) {
        var f=(ObjectNode)json.readTree(getClass().getResourceAsStream("/finance/data/valid.json")).get("fact");
        f.put("value",units).put("currency",currency).put("decimals",precision);
        ((ObjectNode)f.get("ref")).put("documentId",UUID.randomUUID().toString());
        ((ObjectNode)f.get("evidence")).put("sourceFamily",family).put("externalDocId",file).put("fingerprint",fingerprint);
        return json.treeToValue(f,Fact.class);
    }

    @Test void mirrorsAreNotIndependentAndRoundingCannotHideAnActualConflict() {
        var original=evidence("issuer","report","digest","120000",-4,"CNY");
        var mirror=evidence("exchange","copy","digest","120000",-4,"CNY");
        var duplicate=evidence("press","report",null,"120000",-4,"CNY");
        var rounded=evidence("reviewed","summary",null,"124900",0,"CNY");
        var mismatch=evidence("other","table",null,"125001",0,"CNY");
        var different=evidence("other","table",null,"80000",-4,"USD");
        var rows=EvidenceComparison.reconcile(List.of(original,mirror,duplicate,rounded,mismatch,different));
        assertEquals(5,rows.size());
        assertEquals(List.of(rounded.ref()),rows.getFirst().checks());
        assertEquals(List.of(mismatch.ref()),rows.getFirst().conflicts());
        assertFalse(rows.getFirst().quality().verified());
        assertTrue(rows.getLast().checks().isEmpty() && rows.getLast().conflicts().isEmpty());
    }

    @Test void validateSharedSamples() throws Exception {
        var types = Map.of("subject", Subject.class, "access", Access.class, "query", Query.class,
                "readResult", ReadResult.class, "quality", Quality.class, "factRef", FactRef.class,
                "fact", Fact.class, "snapshot", Snapshot.class);
        var valid = json.readTree(getClass().getResourceAsStream("/finance/data/valid.json"));
        var invalid = json.readTree(getClass().getResourceAsStream("/finance/data/invalid.json"));
        types.forEach((name, type) -> {
            var item = json.treeToValue(valid.required(name), type);
            assertEquals(item, json.readValue(json.writeValueAsBytes(item), type));
            assertThrows(RuntimeException.class, () -> json.treeToValue(invalid.required(name), type), name);
        });
    }
}
