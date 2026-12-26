package com.linkmind.channel.im.live;

import java.time.Instant;
import java.util.UUID;

/**
 * Reserved server-side boundary. No provider, routes, client credentials or call controls are installed.
 * A future signalling service must verify human membership at issue and admission, and revoke existing
 * sessions when the room epoch changes. A room id alone or an Agent grant cannot confer call access.
 */
public interface RtcProvider {
    enum Mode { AUDIO, VIDEO }
    record Participant(UUID room, long membershipEpoch, UUID human) {}
    record Admission(UUID session, String joinToken, Instant expiresAt) {
        @Override public String toString() { return "Admission[redacted]"; }
    }

    Admission admit(UUID call, Participant participant, Mode mode);
    void revoke(UUID call, Participant participant);
}
