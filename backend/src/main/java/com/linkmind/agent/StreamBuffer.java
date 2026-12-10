package com.linkmind.agent;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

final class StreamBuffer {
    private final ScheduledExecutorService timer;
    private final int millis;
    private final int bytes;
    private final Predicate<String> persist;
    private final Runnable abort;
    private final StringBuilder pending = new StringBuilder();
    private ScheduledFuture<?> scheduled;
    private RuntimeException failure;
    private int pendingBytes;
    private long generation;
    private boolean first = true;
    private boolean stopped;

    StreamBuffer(ScheduledExecutorService timer, int millis, int bytes, Predicate<String> persist, Runnable abort) {
        this.timer = timer;
        this.millis = millis;
        this.bytes = bytes;
        this.persist = persist;
        this.abort = abort;
    }

    synchronized boolean accept(String text) {
        if (stopped) return false;
        if (text.isEmpty()) return true;
        int size = text.getBytes(StandardCharsets.UTF_8).length;
        if (first || millis == 0 || size >= bytes) {
            first = false;
            flush();
            return !stopped && write(text);
        }
        if (pending.isEmpty()) {
            long ticket = ++generation;
            scheduled = timer.schedule(() -> timedFlush(ticket), millis, TimeUnit.MILLISECONDS);
        }
        pending.append(text);
        pendingBytes += size;
        if (pendingBytes >= bytes) flush();
        return !stopped;
    }

    private synchronized void timedFlush(long ticket) {
        // 定时回调可能已在等锁。只有当前这一批的回调可以刷出缓冲区。
        if (ticket != generation || stopped) return;
        try {
            flush();
        } catch (RuntimeException unavailable) {
            failure = unavailable;
            stopped = true;
            abort.run();
        }
    }

    synchronized boolean finish() {
        if (failure != null) throw failure;
        if (!stopped) flush();
        return !first;
    }

    private boolean write(String text) {
        stopped = !persist.test(text);
        return !stopped;
    }

    private void flush() {
        generation++;
        if (scheduled != null) scheduled.cancel(false);
        if (pending.isEmpty()) return;
        String text = pending.toString();
        pending.setLength(0);
        pendingBytes = 0;
        write(text);
    }
}
