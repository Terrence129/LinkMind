package com.linkmind.channel.im.agents;

import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.turn.Turn;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
record AgentMaterials(AgentMapper db,AgentWorkMapper work) implements InputGuard.Materials {
    @Override public boolean workerCurrent(Turn turn) {
        if (writing() && !work.reserveInput(turn.turnId(),turn.owner())) return false;
        return work.current(turn.turnId(),turn.owner());
    }

    public Set<UUID> stale(Turn work, Collection<UUID> operations) {
        var ids=operations.stream().map(UUID::toString).collect(Collectors.joining(","));
        if (!writing()) return db.stale(ids);
        var stale=new HashSet<>(db.busy(ids));
        stale.addAll(db.stale(ids));
        return stale;
    }

    private static boolean writing() {
        return TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly();
    }
}
