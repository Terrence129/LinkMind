package com.linkmind.conversation.notice;

import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/** Use persisted input dependencies, never content matching, to require a result-specific grant. */
@Component
record NoticeAuthority(NoticeMapper db, Optional<NoticeSharing> sharing) {
    boolean permits(String owner, UUID turn, UUID operation, UUID target,
                    String mode, String material, String composition) {
        if (db.restrictedSource(turn)) return false;
        if (!db.usesResult(owner,turn,operation)) return true;
        return sharing.isPresent() && sharing.get().permits(owner,turn,operation,target,mode,material,composition);
    }

    NoticeMapper.Notice forReader(String owner, NoticeMapper.Notice n, boolean ownerReview) {
        if (!db.restrictedSource(n.sourceTurn())) {
            if (!db.usesResult(owner,n.sourceTurn(),n.id())) return n;
            if (ownerReview && sharing.isPresent() && sharing.get().visible(owner,n.sourceTurn(),n.id(),
                    n.target(),n.mode(),n.material(),n.composition())) return n;
        }
        // The status is durable. An expired approval or the model's directory cannot read its payload.
        return new NoticeMapper.Notice(n.id(),n.mainId(),n.sourceTurn(),n.workId(),n.target(),n.title(),
                n.threadId(),n.mode(),"这条通知的内容受限",n.state(),n.version(),n.targetTurn(),null,
                n.sendId(),n.serverId(),n.kind(),n.application(),n.label(),"{\"withheld\":true}",null,n.createdAt(),n.sourceMessage());
    }

    boolean permits(String owner, NoticeMapper.Notice n) {
        return permits(owner,n.sourceTurn(),n.id(),n.target(),n.mode(),n.material(),n.composition());
    }
}
