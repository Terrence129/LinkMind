package com.linkmind.conversation.turn;

import com.linkmind.conversation.turn.Turn.ToolProgress;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

class ReadReceiptBatchTest {
    @Test void onlyExactEarlierReadRowsAreShared() {
        var json=new ObjectMapper();
        var earlier=json.readTree("{\"receipt\":{\"history\":[{\"quote\":\"first\",\"sourceId\":\"A\"}]}}");
        var later=json.readTree("{\"receipt\":{\"revisionWindow\":{\"basis\":\"requested\"},\"history\":[{\"sourceId\":\"A\",\"quote\":\"first\"},{\"sourceId\":\"B\",\"quote\":\"first\"}]}}");
        var tool=new ToolProgress(null,null,1,"memory_search","SUCCEEDED",null,null);
        var original=earlier.deepCopy();
        var rows=List.<JsonNode>of(earlier,later);
        ReadReceiptBatch.referenceDuplicates(json,List.of(tool,tool),rows);
        assertEquals(original,earlier);
        assertTrue(later.at("/receipt/history/0/sameEvidenceAs").asString().contains("history[0]"));
        assertEquals("B",later.at("/receipt/history/1/sourceId").asString());
        assertEquals("requested",later.at("/receipt/revisionWindow/basis").asString());
    }
}
