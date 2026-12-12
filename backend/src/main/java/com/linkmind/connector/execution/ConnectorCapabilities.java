package com.linkmind.connector.execution;

import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.connector.ConnectorRuntime;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
record ConnectorCapabilities(ConnectorRuntime runtime) implements AgentTool.Provider {
    public List<AgentTool> tools(AgentTool.Scope scope) {
        if (!scope.webOwner() && !"WORKER".equals(scope.entry())) return List.of();
        return ConnectorTools.forEntry(scope.entry()).stream().map(def -> new AgentTool(def,
                ConnectorTools.discovery(def.name()) ? Policy.PARALLEL : Policy.WRITE,
                c -> runtime.run(c.turn(), c.step(), c.proposal(), c.arguments(), c.budget()::stopped))).toList();
    }
}
