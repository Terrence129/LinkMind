package com.linkmind.model.responses;

import java.net.http.WebSocket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** One Responses request chain on one connection. Only the caller writes JSON events. */
public final class ResponsesSocket implements WebSocket.Listener {
    private static final int MAX_EVENT_SIZE = 4_000_000;
    private final BlockingQueue<Event> events = new LinkedBlockingQueue<>(128);
    private final StringBuilder fragments = new StringBuilder();
    private volatile boolean closed;

    @Override
    public void onOpen(WebSocket socket) {
        socket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
        fragments.append(data);
        if (fragments.length() > MAX_EVENT_SIZE || last && !events.offer(new Event(fragments.toString()))) {
            closed = true;
            socket.abort();
        } else {
            if (last) fragments.setLength(0);
            socket.request(1);
        }
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
        signalClose();
        return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
        signalClose();
    }

    public void signalClose() {
        closed = true;
        wake();
    }

    public void wake() {
        events.offer(new Event(null));
    }

    public Event next() throws InterruptedException {
        return events.poll(250, TimeUnit.MILLISECONDS);
    }

    public boolean closed() {
        return closed && events.isEmpty();
    }

    public record Event(String text) {}
}
