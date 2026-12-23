package com.linkmind.finance.calculation;

import java.util.HashSet;
import java.util.List;

/** Scenario literals replace named roles on the original base. They never overwrite evidence. */
public record CalcInput(String method, String version, List<Operand> operands, List<Operand> scenario) {
    public CalcInput {
        operands = List.copyOf(operands);
        scenario = List.copyOf(scenario);
        var roles = new HashSet<String>();
        if (!Operand.identifier(method) || !"2".equals(version) || operands.isEmpty() || operands.size() > 128
                || operands.stream().anyMatch(o -> !roles.add(o.role()))
                || scenario.stream().anyMatch(o -> o.literal() == null || !roles.remove(o.role())))
            throw new IllegalArgumentException("calculation");
    }
}
