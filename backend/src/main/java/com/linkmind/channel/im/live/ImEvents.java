package com.linkmind.channel.im.live;

import com.linkmind.account.AccountAccess;
import com.linkmind.persistence.PostgresNotifications;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Owner-scoped invalidations only. Snapshots and history always go through current ACLs. */
@RestController
final class ImEvents {
    private final AccountAccess accounts;
    private final PostgresNotifications events;
    private final ConcurrentHashMap<String, Set<Client>> subscribers = new ConcurrentHashMap<>();
    private volatile boolean stopped;
    private Thread listener;

    ImEvents(AccountAccess accounts, PostgresNotifications events) {
        this.accounts = accounts;
        this.events = events;
    }

    @GetMapping(value = "/api/im/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter open(HttpServletRequest request, HttpServletResponse response) {
        String owner = accounts.requireWorkspace(request);
        var client = new Client(owner, request.getSession(false));
        subscribers.compute(owner, (id, clients) -> {
            if (clients == null) clients = ConcurrentHashMap.newKeySet();
            if (clients.size() >= 16) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
            clients.add(client);
            return clients;
        });
        response.setHeader("X-Accel-Buffering", "no");
        client.emitter.onCompletion(client::close);
        client.emitter.onError(error -> client.close());
        client.emitter.onTimeout(client::close);
        client.invalidate();
        Thread.startVirtualThread(client::pump);
        start();
        return client.emitter;
    }

    private synchronized void start() {
        if (!stopped && listener == null) listener = Thread.ofVirtual().name("im-listener").start(this::listen);
    }

    private void listen() {
        try {
            int delay = 1;
            while (!stopped && !subscribers.isEmpty()) {
                try {
                    events.subscribe(() -> !stopped && !subscribers.isEmpty(), this::reconcile, owner -> {
                        var clients = subscribers.get(owner);
                        if (clients != null) clients.forEach(Client::invalidate);
                    });
                    delay = 1;
                } catch (Exception unavailable) {
                    if (stopped) return;
                    LoggerFactory.getLogger(ImEvents.class).warn("IM notifications interrupted, reconnecting in {}s", delay);
                    // Even if LISTEN alone is unavailable, active clients can still catch up over HTTP.
                    reconcile();
                    TimeUnit.SECONDS.sleep(delay);
                    delay = Math.min(15, delay * 2);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                listener = null;
                if (!subscribers.isEmpty()) start();
            }
        }
    }

    private void reconcile() {
        subscribers.values().forEach(clients -> clients.forEach(Client::invalidate));
    }

    @PreDestroy
    synchronized void shutdown() {
        stopped = true;
        if (listener != null) listener.interrupt();
        subscribers.values().forEach(clients -> clients.forEach(Client::close));
    }

    // A slow network must never stall the PostgreSQL listener or build a queue per message.
    private final class Client {
        final String owner;
        final HttpSession session;
        final SseEmitter emitter = new SseEmitter(TimeUnit.MINUTES.toMillis(30));
        final ArrayBlockingQueue<Boolean> changes = new ArrayBlockingQueue<>(1);
        volatile boolean closed;

        Client(String owner, HttpSession session) {
            this.owner = owner;
            this.session = session;
        }

        void invalidate() { changes.offer(true); }

        void close() {
            closed = true;
            invalidate();
            subscribers.computeIfPresent(owner, (id, clients) -> {
                clients.remove(this);
                return clients.isEmpty() ? null : clients;
            });
        }

        void pump() {
            try {
                long check = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!closed) {
                    boolean sync = changes.poll(15, TimeUnit.SECONDS) != null;
                    if (closed) break;
                    if (System.nanoTime() >= check) {
                        if (!owner.equals(accounts.owner(session))) break;
                        check = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                    }
                    if (sync) {
                        emitter.send(SseEmitter.event().name("sync").data("1").reconnectTime(1500));
                        Thread.sleep(12);
                    } else {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException disconnected) {
                // The browser reconnects with current credentials and gets an immediate refresh.
            } finally {
                boolean complete = !closed;
                close();
                // A simultaneous tab close can invalidate Tomcat's async context
                // between the final poll and complete(). It is already detached.
                if (complete) {
                    try { emitter.complete(); }
                    catch (IllegalStateException disconnected) { /* Container finished first. */ }
                }
            }
        }
    }
}
