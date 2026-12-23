package com.linkmind.finance.data.evidence;

import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DataContractsTest {
    private final ObjectMapper json = new ObjectMapper();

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
