package com.linkmind.media;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.*;
import java.io.IOException;
import java.io.OutputStream;
import com.linkmind.voice.Wave;

/** One disposable sandbox per operation. Only stdin/stdout cross the boundary. */
@Component
public final class MediaWorker {
    public static final String IMAGE="linkmind-media:2";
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
            ready=docker(3,"image","inspect",IMAGE);
            checkAfter=System.currentTimeMillis()+30_000;
            var dir=java.nio.file.Path.of("backend/media");
            if (!java.nio.file.Files.isRegularFile(dir.resolve("process.py"))) dir=java.nio.file.Path.of("media");
            if (!ready && java.nio.file.Files.isRegularFile(dir.resolve("process.py")) && java.nio.file.Files.isRegularFile(dir.resolve("Dockerfile"))) {
                building=true;
                String context=dir.toString();
                Thread.startVirtualThread(()->{
                    boolean built=docker(300,"build","-t",IMAGE,context);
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
        return json.readTree(process(out->json.writeValue(out,request),List.of(IMAGE)));
    }

    /** Decode only for playback. Original bytes remain available for download, and no ASR service is contacted. */
    public byte[] playable(byte[] data) {
        if (!MediaFormat.silk(data)) return data;
        if (data.length>2*1024*1024) throw new IllegalArgumentException();
        String wav=run(Map.of("silkPreview",Base64.getEncoder().encodeToString(data))).path("wav").asString();
        return Wave.read(Base64.getDecoder().decode(wav)).bytes();
    }

    // The existing media image ships FFmpeg. Stream one lossless recording without a host temp file.
    public byte[] opus(Wave wave) {
        byte[] data=process(out->out.write(wave.bytes()),List.of("--entrypoint=python",IMAGE,"-IBc",
                "import os,imageio_ffmpeg as f,sys; os.execl(f.get_ffmpeg_exe(),'ffmpeg',*sys.argv[1:])",
                "-nostdin","-loglevel","error","-protocol_whitelist","pipe","-f","wav","-i","pipe:0",
                "-c:a","libopus","-b:a","32k","-application","voip","-f","ogg","pipe:1"));
        if (data.length<36 || !new String(data,0,4,java.nio.charset.StandardCharsets.US_ASCII).equals("OggS")
                || !new String(data,28,8,java.nio.charset.StandardCharsets.US_ASCII).equals("OpusHead"))
            throw new IllegalArgumentException("Invalid Opus recording");
        return data;
    }

    private interface Input { void write(OutputStream out) throws IOException; }

    private byte[] process(Input input,List<String> args) {
        if (!available() || !slots.tryAcquire()) throw new IllegalStateException("Media worker unavailable");
        String name="linkmind-"+UUID.randomUUID();

        try (var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var command=new ArrayList<>(List.of("docker","run","--pull=never","--rm","--name",name,"-i","--network=none",
                    "--read-only","--user=65534:65534","--cap-drop=ALL","--security-opt=no-new-privileges",
                    "--pids-limit=32","--cpus=1","--memory=768m","--memory-swap=768m",
                    "--tmpfs=/tmp:rw,noexec,nosuid,nodev,size=48m","--log-driver=none"));
            command.addAll(args);
            var child=new ProcessBuilder(command)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();

            try {
                var writing=pool.submit(()->{
                    try (var out=child.getOutputStream()) { input.write(out); }
                    return null;
                });
                var result=pool.submit(()->child.getInputStream().readNBytes(9000001));
                byte[] bytes=result.get(30,TimeUnit.SECONDS);
                writing.get(2,TimeUnit.SECONDS);
                if (bytes.length>9000000 || !child.waitFor(2,TimeUnit.SECONDS) || child.exitValue()!=0)
                    throw new IllegalArgumentException();
                return bytes;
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
