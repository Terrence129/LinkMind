package com.linkmind.conversation.notice;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Use persisted input dependencies, never content matching, to require a result-specific grant. */
@Component
record NoticeAuthority(NoticeMapper db, Optional<NoticeSharing> sharing) {
    boolean permits(String owner, UUID turn, UUID operation, UUID target,
                    String mode, String material, String composition) {
        if (!db.usesResult(owner,turn,operation)) return true;
        return sharing.isPresent() && sharing.get().permits(owner,turn,operation,target,mode,material,composition);
    }

    boolean permits(String owner, NoticeMapper.Notice n) {
        return permits(owner,n.sourceTurn(),n.id(),n.target(),n.mode(),n.material(),n.composition());
    }
}
