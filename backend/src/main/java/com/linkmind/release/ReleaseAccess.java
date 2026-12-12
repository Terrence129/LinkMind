package com.linkmind.release;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record ReleaseAccess(@Value("${LINKMIND_RELEASE_CREATOR:local}") String creatorId,
                            ReleaseMapper releases, ChannelMapper channels) {
    boolean creator(String owner) {
        return !creatorId.isBlank() && creatorId.equals(owner);
    }

    boolean engineering(Scope scope) {
        if (!creator(scope.owner())) return false;
        if (scope.personal()) return scope.ownerIngress() ? channels.ownerTurnAllowed(scope.turn().turnId())
                : releases.hasOwnerInput(scope.owner(), scope.turn().turnId());
        return "EXTERNAL".equals(scope.entry())
                && releases.creatorMention(scope.owner(), scope.turn().turnId(), scope.conversationId());
    }
}
