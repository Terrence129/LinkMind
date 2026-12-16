package com.linkmind.agent;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

final class StreamBuffer {
    @Component
    static final class Settings {
        private final ScheduledExecutorService timer = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        private final int millis;
        private final int bytes;

        Settings(@Value("${linkmind.events.merge-millis}") int millis,
                @Value("${linkmind.events.merge-bytes}") int bytes) {
            if (millis < 0 || millis > 1000 || bytes < 1 || bytes > 65_536)
                throw new IllegalArgumentException("Invalid LINKMIND_EVENT_MERGE_MILLIS or LINKMIND_EVENT_MERGE_BYTES");
            this.millis = millis;
            this.bytes = bytes;
        }

        @PreDestroy
        void stop() { timer.shutdownNow(); }
    }

    private final Settings config;
    private final Predicate<String> persist;
    private final Runnable abort;
    private final StringBuilder pending = new StringBuilder();
    private ScheduledFuture<?> scheduled;
    private RuntimeException failure;
    private int pendingBytes;
    private long generation;
    private boolean first = true;
    private boolean stopped;

    StreamBuffer(Settings config, Predicate<String> persist, Runnable abort) {
        this.config = config;
        this.persist = persist;
        this.abort = abort;
    }

    synchronized boolean accept(String text) {
        if (stopped) return false;
        if (text.isEmpty()) return true;
        if (first || config.millis == 0) {
            first = false;
            return write(text);
        }
        pending.append(text);
        pendingBytes += text.getBytes(StandardCharsets.UTF_8).length;
        if (pendingBytes >= config.bytes) flush();
        else if (scheduled == null) {
            long ticket = ++generation;
            scheduled = config.timer.schedule(() -> timedFlush(ticket), config.millis, TimeUnit.MILLISECONDS);
        }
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
        scheduled = null;
        if (pending.isEmpty()) return;
        String text = pending.toString();
        pending.setLength(0);
        pendingBytes = 0;
        write(text);
    }
}
