package com.linkmind.agent;

import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.MemoryTools;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/** Each provider-native result keeps its own query window, row order and status. Identical
 * passages already present in this batch can reference the full preceding result. */
final class ReadReceiptBatch {
    private record Row(String section,JsonNode value) {}
    private record Position(int result,int index) {}

    static void referenceDuplicates(ObjectMapper json,List<ToolProgress> tools,List<JsonNode> envelopes) {
        if (tools.size()<2) return;
        Map<Row,Position> seen=new HashMap<>();
        for (int i=0;i<tools.size();i++) {
            var tool=tools.get(i);
            if (!"SUCCEEDED".equals(tool.state()) || !MemoryTools.EVIDENCE_READS.contains(tool.tool())) continue;
            var receipt=envelopes.get(i).path("receipt");
            for (String section:List.of("revisions","history","pendingReview")) {
                if (!(receipt.path(section) instanceof ArrayNode rows)) continue;
                for (int j=0;j<rows.size();j++) {
                    var key=new Row(section,rows.get(j));
                    var prior=seen.putIfAbsent(key,new Position(i+1,j));
                    if (prior!=null && prior.result()!=i+1)
                        rows.set(j,json.createObjectNode().put("sameEvidenceAs","tool result "+prior.result()+", "+section+"["+prior.index()+"] (zero-based row)"));
                }
            }
        }
    }
}
