package com.linkmind.channel.im.agents;

import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.turn.Turn;
import org.springframework.stereotype.Component;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
record AgentMaterials(AgentMapper db,AgentWorkMapper work) implements InputGuard.Materials {
    @Override public boolean workerCurrent(Turn turn) {
        return work.current(turn.turnId(),turn.owner());
    }

    public Set<UUID> stale(Turn work, Collection<UUID> operations) {
        return db.stale(operations.stream().map(UUID::toString).collect(Collectors.joining(",")));
    }
}
