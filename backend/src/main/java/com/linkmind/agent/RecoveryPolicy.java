package com.linkmind.agent;

import com.linkmind.model.ModelClient.Result;
import com.linkmind.model.ModelFault;
import java.util.concurrent.ThreadLocalRandom;

/** Lives for one turn, including summaries, tool continuations and changes of direction. */
final class RecoveryPolicy {
    private int retries;
    private long waiting;

    long reserve(Result failure, int repeated, long remaining) {
        if (!ModelFault.recoverable(failure.reason()) || retries >= 3) return 0;
        int limit = "MODEL_RESPONSE_FAILED".equals(failure.reason()) ? 1 : 2;
        if (repeated >= limit) return 0;
        long base = repeated == 0 ? 1000 : 3000;
        long delay = ThreadLocalRandom.current().nextLong(base * 3 / 4, base * 5 / 4 + 1);
        if (failure.fault()!=null && failure.fault().retryAfterMs()!=null)
            delay = Math.max(delay, failure.fault().retryAfterMs());
        if (delay > 15000 - waiting || delay >= remaining) return 0;
        retries++;
        waiting += delay;
        return delay;
    }
}
