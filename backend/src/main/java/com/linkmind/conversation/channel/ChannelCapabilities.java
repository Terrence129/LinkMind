package com.linkmind.conversation.channel;

import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.archive.ArchiveTools;
import com.linkmind.conversation.notice.NoticeMapper;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

@Component
record ChannelCapabilities(ChannelMapper channel, ChannelTools channels, ArchiveTools archives,
                           NoticeMapper notices, ChannelOperations operations) implements AgentTool.Provider {
    public List<AgentTool> tools(AgentTool.Scope scope) {
        var turn = scope.turn();
        var result = new ArrayList<AgentTool>();
        if ("EXTERNAL".equals(scope.entry())) {
            var app = channel.forTurn(turn.owner(),turn.turnId()).orElseThrow().application();
            boolean internal = notices.internal(turn.turnId());
            if (!internal && channel.canDelegate(turn.turnId()))
                result.add(AgentTool.local(ChannelTools.DELEGATE, Policy.CLOSE, operations::decideChannel));
            result.add(AgentTool.local(channels.decision(app,internal), Policy.CLOSE, operations::decideChannel));
            result.add(AgentTool.local(ChannelTools.QUESTION, Policy.CLOSE, operations::decideChannel));
        }
        archives.definition(turn.owner(),turn.conversationId(),scope.entry(),turn.turnId()).ifPresent(read ->
            result.add(new AgentTool(read, Policy.READ, c -> {
                var request = operations.beginArchive(turn, c.step(), c.id(), c.arguments(), c.budget().stopped());
                if (request.grant() == null) return request.status();
                JsonNode response;
                List<String> images=List.of();
                try {
                    response = archives.read(request.grant());
                    images=archives.inspect(request.grant(),response,turn.choice().vision(turn.settings()));
                } catch (RuntimeException failure) {
                    response = null;
                }
                return operations.finishArchive(turn, c.step(), c.id(), c.arguments(),
                        request.grant(), response, c.budget().stopped()).withImages(images);
            })));
        return result;
    }
}
