package com.linkmind.conversation.result;

import java.time.OffsetDateTime;
import java.util.UUID;

public record ResultLink(UUID messageId, String messageRevision, UUID turnId, UUID resultId,
                         int boundRev, int rev, int headRev, String status, boolean active,
                         long privacyEpoch, String rightsEpoch, OffsetDateTime expiresAt, OffsetDateTime validUntil) {
    ResultLink limit(OffsetDateTime deadline) {
        if (!deadline.isBefore(validUntil)) return this;
        return new ResultLink(messageId,messageRevision,turnId,resultId,boundRev,rev,headRev,status,active,
                privacyEpoch,rightsEpoch,expiresAt,deadline);
    }

    public record Selection(UUID resultId, int rev, Cell cellId) {}
    public record Cell(String dataset, String row, String column) {}
    public record Check(UUID resultId, int rev, UUID messageId, String messageRevision,
                        long privacyEpoch, String rightsEpoch) {}
}
