package com.linkmind.agent;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Runs a check on every tick while work remains, otherwise when woken or once per idle interval. */
final class IdleCheck {
    private final long idleNanos;
    private final LongSupplier clock;
    private final AtomicBoolean woken = new AtomicBoolean(true);
    private volatile boolean more;
    private volatile long checkedAt;

    IdleCheck(Duration idle) {
        this(idle, System::nanoTime);
    }

    IdleCheck(Duration idle, LongSupplier clock) {
        this.idleNanos = idle.toNanos();
        this.clock = clock;
    }

    void wake() {
        woken.set(true);
    }

    /** A check that fails before {@link #done} keeps later ticks checking. */
    boolean due() {
        long now = clock.getAsLong();
        if (!woken.getAndSet(false) && !more && now - checkedAt < idleNanos) return false;
        checkedAt = now;
        more = true;
        return true;
    }

    void done(boolean more) {
        this.more = more;
    }
}
