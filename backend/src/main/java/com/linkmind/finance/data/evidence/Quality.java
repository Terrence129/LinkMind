package com.linkmind.finance.data.evidence;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.*;

public record Quality(Presence presence, Set<Flag> flags, String reason) {
    public enum Presence {
        AVAILABLE, MISSING, UNSUPPORTED, FAILED, DENIED, UNKNOWN;
        @JsonValue public String wire() { return name().toLowerCase(Locale.ROOT); }
    }
    public enum Flag {
        STALE, FALLBACK, ESTIMATED, PARTIAL, CONFLICT, SUPERSEDED, UNVERIFIED;
        @JsonValue public String wire() { return name().toLowerCase(Locale.ROOT); }
    }
    public Quality {
        flags = Set.copyOf(flags);
        if (presence == null || (presence != Presence.AVAILABLE || !flags.isEmpty()) && (reason == null || reason.isBlank()))
            throw new IllegalArgumentException("missing_quality_reason");
    }
    public static Quality available() { return new Quality(Presence.AVAILABLE, Set.of(), null); }
    public static Quality gap(Presence presence, String reason) { return new Quality(presence, Set.of(), reason); }
    public Quality with(Flag flag, String why) {
        var next = EnumSet.of(flag);
        next.addAll(flags);
        return new Quality(presence, next, reason == null ? why : reason + ", " + why);
    }
    public boolean verified() {
        return presence == Presence.AVAILABLE && Collections.disjoint(flags,
                EnumSet.of(Flag.CONFLICT, Flag.SUPERSEDED, Flag.UNVERIFIED, Flag.ESTIMATED));
    }
}
