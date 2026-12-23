package com.linkmind.conversation.notice;

import java.util.Optional;
import java.util.UUID;

/** Result providers revalidate the original Web selection, exact authorized projection, version,
 * purpose and destination. A share preview alone never authorizes an outbound delivery. */
public interface NoticeSharing {
    boolean permits(String owner, UUID sourceTurn, UUID operation, UUID target,
                    String mode, String material, String composition);

    /** A directory entry is not authorization to share this revision. */
    boolean recipient(String owner, UUID conversation, UUID message, UUID target);

    /** Create an exact, review-only proposal from the original selection. No caller supplies text. */
    Optional<String> prepare(String owner, UUID turn, UUID operation, UUID target, String composition);

    /** Recheck a saved projection for the owner without issuing a new authorization. */
    boolean visible(String owner, UUID sourceTurn, UUID operation, UUID target,
                    String mode, String material, String composition);
}
