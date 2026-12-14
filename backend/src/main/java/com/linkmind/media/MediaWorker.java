package com.linkmind.media;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.*;
import java.io.IOException;

/** One disposable sandbox per operation. Only stdin/stdout cross the boundary. */
@Component
public final class MediaWorker {
    private final ObjectMapper json;
    private final Semaphore slots=new Semaphore(3);
    private final boolean available;

    public MediaWorker(ObjectMapper json) {
        this.json=json;
        boolean ready=false;
        try {
            var probe=new ProcessBuilder("docker","image","inspect","linkmind-media:1")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            ready=probe.waitFor(3,TimeUnit.SECONDS) && probe.exitValue()==0;
            if (!ready) probe.destroyForcibly();
        } catch (IOException ignored) {
        } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        available=ready;
    }
    public boolean available() { return available; }

    JsonNode run(Map<String,?> request) {
        if (!available || !slots.tryAcquire()) throw new IllegalStateException("Media worker unavailable");
        String name="linkmind-"+UUID.randomUUID();

        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var child=new ProcessBuilder("docker","run","--pull=never","--rm","--name",name,"-i","--network=none",
                    "--read-only","--user=65534:65534","--cap-drop=ALL","--security-opt=no-new-privileges",
                    "--pids-limit=32","--cpus=1","--memory=768m","--memory-swap=768m",
                    "--tmpfs=/tmp:rw,noexec,nosuid,nodev,size=48m","--log-driver=none","linkmind-media:1")
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();

            try {
                var result=pool.submit(()->{
                    try (var out=child.getOutputStream()) { json.writeValue(out,request); }
                    return child.getInputStream().readNBytes(9000001);
                });
                byte[] bytes=result.get(30,TimeUnit.SECONDS);
                if (bytes.length>9000000 || !child.waitFor(2,TimeUnit.SECONDS) || child.exitValue()!=0)
                    throw new IllegalArgumentException();
                return json.readTree(bytes);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    new ProcessBuilder("docker","rm","-f",name).start();
                }
            }
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Media processing failed");
        } finally { slots.release(); }
    }
}
