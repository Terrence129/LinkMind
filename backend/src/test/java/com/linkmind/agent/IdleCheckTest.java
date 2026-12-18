package com.linkmind.agent;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class IdleCheckTest {
    private final AtomicLong now = new AtomicLong(42);
    private final IdleCheck check = new IdleCheck(Duration.ofSeconds(1), now::get);

    private void advance(long millis) {
        now.addAndGet(Duration.ofMillis(millis).toNanos());
    }

    @Test void checksAtStartThenOncePerIdleInterval() {
        assertTrue(check.due());
        check.done(false);
        advance(999);
        assertFalse(check.due());
        advance(1);
        assertTrue(check.due());
    }

    @Test void aWakeChecksOnTheNextTick() {
        check.due();
        check.done(false);
        advance(150);
        check.wake();
        assertTrue(check.due());
        check.done(false);
        assertFalse(check.due());
    }

    @Test void keepsCheckingEveryTickWhileWorkRemains() {
        check.due();
        check.done(true);
        for (int tick = 0; tick < 5; tick++) {
            advance(150);
            assertTrue(check.due());
            check.done(true);
        }
        check.done(false);
        advance(150);
        assertFalse(check.due());
    }

    @Test void aCheckThatFailsIsRetriedOnTheNextTick() {
        check.due();
        check.done(false);
        advance(1000);
        assertTrue(check.due()); // The database call then throws, so done() is never reached.
        advance(150);
        assertTrue(check.due());
    }

    @Test void aWakeDuringACheckIsNotLost() {
        check.due();
        check.wake(); // Committed after the check started, so the check may have missed it.
        check.done(false);
        assertTrue(check.due());
    }

    @Test void anIdleMinuteAtTheSchedulerTickRatesCostsOneCheckPerSecond() {
        for (long tickMillis : new long[] {150, 350}) {
            var idle = new IdleCheck(Duration.ofSeconds(1), now::get);
            int checks = 0;
            for (long elapsed = 0; elapsed < 60_000; elapsed += tickMillis, advance(tickMillis)) {
                if (idle.due()) {
                    checks++;
                    idle.done(false);
                }
            }
            // Before, every tick ran a check: 400 for the queue and 172 for orphans.
            assertTrue(checks <= 60, tickMillis + " ms ticks ran " + checks + " checks");
            assertTrue(checks >= 50, tickMillis + " ms ticks ran " + checks + " checks");
        }
    }
}
