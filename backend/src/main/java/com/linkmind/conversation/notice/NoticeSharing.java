package com.linkmind.conversation.notice;

import java.util.UUID;

/** Result providers revalidate the original Web selection, exact authorized projection, version,
 * purpose and destination. A share preview alone never authorizes an outbound delivery. */
@FunctionalInterface
public interface NoticeSharing {
    boolean permits(String owner, UUID sourceTurn, UUID operation, UUID target,
                    String mode, String material, String composition);

    /** Recheck a saved projection for the owner without issuing a new authorization. */
    default boolean visible(String owner, UUID sourceTurn, UUID operation, UUID target,
                            String mode, String material, String composition) {
        return false;
    }
}
