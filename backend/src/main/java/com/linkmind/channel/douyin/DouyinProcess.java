package com.linkmind.channel.douyin;

import com.linkmind.account.AccountAccess;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** One local child for the authorised assistant. No network listener or inherited backend secrets. */
@Component
final class DouyinProcess {
    private final ObjectMapper json;
    private final AccountAccess access;
    final String owner;
    final String account;
    private final Path dir;
    private final Path data;
    private final java.util.concurrent.ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private Process child;
    private FileChannel lockFile;
    private FileLock lock;
    private BufferedReader input;
    private BufferedWriter output;
    private UUID generation;
    private Instant expires;
    private int failures;
    private Instant onlineSince;
    private Instant restartAfter = Instant.MIN;

    DouyinProcess(ObjectMapper json, AccountAccess access,
                  @Value("${linkmind.douyin.owner}") String owner,
                  @Value("${linkmind.douyin.account}") String account,
                  @Value("${linkmind.douyin.bundle}") String bundle,
                  @Value("${linkmind.douyin.data}") String data) {
        this.json=json;
        this.access=access;
        this.owner=owner;
        this.account=account;
        Path root=Files.isDirectory(Path.of("backend")) ? Path.of("") : Path.of("..");
        this.dir=(bundle.isBlank()?root.resolve("channels/douyin/dist"):Path.of(bundle)).toAbsolutePath().normalize();
        this.data=Path.of(data).toAbsolutePath().resolve(UUID.nameUUIDFromBytes(
                (owner + "/" + account).getBytes(StandardCharsets.UTF_8)).toString());
    }

    boolean authorised(String user) {
        return !owner.isBlank() && owner.equals(user) && account.matches("[1-9][0-9]{0,39}") && access.active(user);
    }

    boolean installed() {
        try {
            return Files.isExecutable(dir.resolve("node")) && Files.isRegularFile(dir.resolve("entry.mjs"))
                    && "f6eee669c39094224e00c6b877e1964d9da4e393".equals(Files.readString(dir.resolve("SDK-REVISION")).strip());
        } catch (IOException unavailable) { return false; }
    }

    synchronized UUID generation() { return generation; }

    synchronized void start(boolean restore) {
        if (!installed() || !authorised(owner)) throw new IllegalStateException();
        if (restore && child!=null) {
            if (child.isAlive()) return;
            failed();
        }
        if (restore && (Instant.now().isBefore(restartAfter) || failures>=3)) return;
        if (!restore) {
            failures=0;
            restartAfter=Instant.MIN;
        }
        stop();
        int priorFailures=failures;
        try {
            Files.createDirectories(data, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            lockFile=FileChannel.open(data.resolve("running.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            lock=lockFile.tryLock();
            if (lock==null) throw new IOException();
            var builder=new ProcessBuilder(dir.resolve("node").toString(),dir.resolve("entry.mjs").toString())
                    .directory(data.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().clear();
            builder.environment().put("HOME",data.toString());
            child=builder.start();
            input=child.inputReader(StandardCharsets.UTF_8);
            output=child.outputWriter(StandardCharsets.UTF_8);
            generation=UUID.randomUUID();
            expires=Instant.now().plusSeconds(180);
            JsonNode hello=call(Map.of("op","start","protocol",1,"account",restore?account:"","expected",account));
            if (hello.path("protocol").asInt(0)!=1) throw new IOException();
        } catch (IOException | RuntimeException failure) {
            if (failures==priorFailures) failed();
            throw new IllegalStateException("抖音服务未能启动");
        }
    }

    synchronized JsonNode status() {
        if (child==null) return json.createObjectNode().put("state",failures>0?"UNAVAILABLE":"OFF");
        if (expires!=null && Instant.now().isAfter(expires)) {
            stop();
            return json.createObjectNode().put("state","EXPIRED");
        }
        var status=call(Map.of("op","status"));
        if ("ONLINE".equals(status.path("state").asString(""))) {
            if (!account.equals(status.path("uid").asString("")) ||
                    !status.path("imUid").asString("").matches("[1-9][0-9]{0,39}")) {
                stop();
                return json.createObjectNode().put("state","ACCOUNT_MISMATCH");
            }
            if (onlineSince==null) onlineSince=Instant.now();
            if (Instant.now().isAfter(onlineSince.plusSeconds(60))) failures=0;
            expires=null;
        } else onlineSince=null;
        return status;
    }

    synchronized JsonNode call(Object request) {
        if (child==null) throw new IllegalStateException("抖音服务未启动");
        Process instance=child;
        var timeout=deadlines.schedule(instance::destroyForcibly,35,TimeUnit.SECONDS);
        JsonNode result;
        try {
            output.write(json.writeValueAsString(request));
            output.newLine();
            output.flush();
            var line=input.readLine();
            if (line==null || line.length()>8_388_608) throw new IOException();
            result=json.readTree(line);
            if (result==null || !result.isObject()) throw new IOException();
        } catch (IOException | RuntimeException failure) {
            failed();
            throw new IllegalStateException("抖音服务中断");
        } finally {
            timeout.cancel(false);
        }
        if (result.has("error")) throw new IllegalStateException("抖音操作暂不可用");
        return result;
    }

    private void failed() {
        failures++;
        restartAfter=Instant.now().plusSeconds(10L*failures);
        stop();
    }

    synchronized void stop() {
        if (child!=null) {
            try {
                if (output!=null) output.write("{\"op\":\"stop\"}\n");
                if (output!=null) output.flush();
                child.waitFor(1,TimeUnit.SECONDS);
            } catch (IOException ignored) {
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            if (child.isAlive()) child.destroyForcibly();
        }
        child=null;
        input=null;
        output=null;
        generation=null;
        onlineSince=null;
        try {
            if (lock!=null) lock.release();
            if (lockFile!=null) lockFile.close();
        } catch (IOException ignored) {}
        lock=null;
        lockFile=null;
    }

    @PreDestroy
    void close() {
        stop();
        deadlines.shutdownNow();
    }
}
