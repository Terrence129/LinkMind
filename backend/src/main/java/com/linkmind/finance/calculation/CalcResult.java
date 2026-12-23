package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.Quality;
import java.util.List;

/** Internal, ordered dependency graph. Never serialize this graph directly to a model or browser. */
public record CalcResult(List<Node> nodes, List<String> notes) {
    public CalcResult {
        nodes = List.copyOf(nodes);
        notes = List.copyOf(notes);
    }

    public record Node(String nodeId, String method, String version, List<String> inputs,
                       String value, String reason, String unit, String currency, int scale,
                       int precision, Operand.Period period, Quality quality, Operand source) {
        public Node {
            inputs = List.copyOf(inputs);
            if ((value == null) == (reason == null) || quality == null || scale < 1)
                throw new IllegalArgumentException("node");
        }
    }
}
