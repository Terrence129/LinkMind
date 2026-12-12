package com.linkmind.conversation.turn;

import com.linkmind.conversation.memory.MemoryTools;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Each provider-native result keeps its own query window, row order and status. Identical
 * passages already present in this batch can reference the full preceding result. */
final class ReadReceiptBatch {
    /** Only the feedback signal ignores a moving clock. Keep requested periods and all actual evidence. */
    static int evidenceHash(ToolProgress result) {
        JsonNode value = result.receipt();
        if (value instanceof ObjectNode receipt && MemoryTools.EVIDENCE_READS.contains(result.tool())
                && "current".equals(receipt.at("/revisionWindow/basis").asString(null))) {
            ObjectNode copy = receipt.deepCopy();
            ObjectNode window = (ObjectNode) copy.get("revisionWindow");
            window.remove("from");
            window.remove("until");
            value = copy;
        }
        return java.util.Objects.hash(result.tool(), result.state(), result.reason(), value);
    }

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
