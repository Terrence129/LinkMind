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
    private volatile boolean ready;
    private volatile long checkAfter;
    private boolean building;

    public MediaWorker(ObjectMapper json) {
        this.json=json;
        available();
    }

    // Throttle probes and rebuild asynchronously when local worker sources are available.
    public synchronized boolean available() {
        if (!building && System.currentTimeMillis()>=checkAfter) {
            ready=docker(3,"image","inspect","linkmind-media:1");
            checkAfter=System.currentTimeMillis()+30_000;
            var dir=java.nio.file.Path.of("backend/media");
            if (!java.nio.file.Files.isRegularFile(dir.resolve("process.py"))) dir=java.nio.file.Path.of("media");
            if (!ready && java.nio.file.Files.isRegularFile(dir.resolve("process.py")) && java.nio.file.Files.isRegularFile(dir.resolve("Dockerfile"))) {
                building=true;
                String context=dir.toString();
                Thread.startVirtualThread(()->{
                    boolean built=docker(300,"build","-t","linkmind-media:1",context);
                    synchronized (this) {
                        ready=built;
                        building=false;
                        checkAfter=System.currentTimeMillis()+(built?30_000:120_000);
                    }
                });
            }
        }
        return ready;
    }

    private static boolean docker(int seconds,String... args) {
        var command=new ArrayList<String>();
        command.add("docker");
        Collections.addAll(command,args);
        try {
            var child=new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (child.waitFor(seconds,TimeUnit.SECONDS)) return child.exitValue()==0;
            child.destroyForcibly();
        } catch (IOException ignored) {
        } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
        return false;
    }

    JsonNode run(Map<String,?> request) {
        if (!available() || !slots.tryAcquire()) throw new IllegalStateException("Media worker unavailable");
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
