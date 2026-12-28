package com.linkmind.channel.douyin;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelMapper.Connection;
import org.springframework.util.FileSystemUtils;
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
    private final String allowedUid;
    private String expected;
    private UUID pending;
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
    record SendStatus(String block,boolean loading) {}
    private static final SendStatus OFFLINE=new SendStatus("抖音尚未连接",false);
    private volatile SendStatus sending=OFFLINE;
    String sendBlock() { return sending.block(); }
    SendStatus sending() { return sending; }
    private Instant restartAfter = Instant.MIN;

    DouyinProcess(ObjectMapper json, AccountAccess access,
                  @Value("${linkmind.douyin.owner}") String owner,
                  @Value("${linkmind.douyin.account}") String account,
                  @Value("${linkmind.douyin.bundle}") String bundle,
                  @Value("${linkmind.douyin.data}") String data) {
        this.json=json;
        this.access=access;
        this.owner=owner;
        this.allowedUid=account;
        Path root=Files.isDirectory(Path.of("backend")) ? Path.of("") : Path.of("..");
        this.dir=(bundle.isBlank()?root.resolve("channels/douyin/dist"):Path.of(bundle)).toAbsolutePath().normalize();
        this.data=Path.of(data).toAbsolutePath();
    }

    boolean authorised(String user) {
        return !owner.isBlank() && owner.equals(user) && (allowedUid.isEmpty() || accepts(allowedUid)) && access.active(user);
    }

    boolean accepts(String uid) {
        return uid.matches("[1-9][0-9]{0,39}") && (allowedUid.isEmpty() || allowedUid.equals(uid));
    }

    synchronized UUID pending() { return pending; }

    synchronized void bound() {
        pending=null;
        expires=null;
    }

    boolean installed() {
        try {
            return Files.isExecutable(dir.resolve("node")) && Files.isRegularFile(dir.resolve("entry.mjs"))
                    && "f6eee669c39094224e00c6b877e1964d9da4e393".equals(Files.readString(dir.resolve("SDK-REVISION")).strip());
        } catch (IOException unavailable) { return false; }
    }

    synchronized UUID generation() { return generation; }

    synchronized void start(Connection binding,boolean restore) {
        if (!installed() || !authorised(owner) || (restore && binding==null)) throw new IllegalStateException();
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
            var mode=PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(this.data,mode);
            Path data;
            if (binding==null) {
                // The new connection keeps this private directory only after confirmation.
                UUID id=UUID.randomUUID();
                data=Files.createDirectory(this.data.resolve(id.toString()),mode);
                pending=id;
                expected=allowedUid;
            } else {
                expected=binding.accountId();
                data=this.data.resolve(binding.id().toString());
                if (!Files.isDirectory(data)) {
                    // Original installations keyed their directory by owner and UID.
                    data=this.data.resolve(UUID.nameUUIDFromBytes(
                            (owner + "/" + expected).getBytes(StandardCharsets.UTF_8)).toString());
                    Files.createDirectories(data,mode);
                }
            }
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
            JsonNode hello=call(Map.of("op","start","protocol",1,"account",restore?expected:"","expected",expected));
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
            String uid=status.path("uid").asString("");
            if (!accepts(uid) || (!expected.isEmpty() && !expected.equals(uid)) ||
                    !status.path("imUid").asString("").matches("[1-9][0-9]{0,39}")) {
                stop();
                return json.createObjectNode().put("state","ACCOUNT_MISMATCH");
            }
            expected=uid;
            if (onlineSince==null) onlineSince=Instant.now();
            if (Instant.now().isAfter(onlineSince.plusSeconds(60))) failures=0;
            if (pending==null) expires=null;
        } else onlineSince=null;
        var issue=status.path("webIssue").asString("");
        boolean unverified="UNVERIFIED".equals(status.path("web").asString(""));
        var block=!"ONLINE".equals(status.path("state").asString("")) ? OFFLINE.block()
                : !status.path("restricted").asBoolean(false) ? null
                : unverified ? switch (issue) {
                    case "VERIFYING" -> "验证期间发送已暂停，完成后请返回后台";
                    case "DRAFT" -> "有未发送的草稿、引用或附件，请先处理，旧回复不会自动重发";
                    case "CLOSED" -> "发送服务已停止，请重新连接";
                    case "STARTING" -> "正在恢复发信登录";
                    case "LOGIN" -> "请扫码验证发信账号";
                    case "UNAVAILABLE" -> "后台发送启动失败，请检查本机 Chrome 后重试";
                    case "PAGE" -> "需要验证发信账号，请检查登录状态";
                    case "LOADING" -> "正在加载发信会话列表，恢复后会自动核验待发回复";
                    case "ROWS" -> "未加载发信会话列表，请打开验证窗口检查登录或加载提示";
                    case "INBOX_FIELDS" -> "会话列表已加载，但无法读取会话编号，已暂停发送";
                    case "INBOX_IDENTITY" -> "会话列表已加载，但无法核实发信账号，请打开验证窗口检查账号";
                    case "FIELDS" -> "网页消息缺少可核验的会话或发送者标识";
                    case "ACCOUNT" -> "网页发件账号与绑定账号不一致";
                    case "CONFLICT" -> "网页消息方向与账号信息冲突";
                    case "MULTIPLE" -> "检测到多个会话，无法唯一定位";
                    case "IDENTITY" -> "已识别聊天消息，但无法核实本人发言身份";
                    default -> "暂时无法读取专用网页的账号信息";
                }
                : "抖音拒绝了当前客户端发信（10509），请在抖音设置中启用后台发送";
        sending=new SendStatus(block,unverified && ("STARTING".equals(issue) || "LOADING".equals(issue)));
        return status;
    }

    // Web and agent have separate grants. Neither supplies a platform address or protocol operation.
    JsonNode messages(Connection c,String thread,String cursor,String anchor,boolean platform,boolean display) {
        if (!authorised(c.ownerId()) || !accepts(c.accountId()) || thread==null) throw new IllegalArgumentException();
        return call(Map.of("op",platform?"history":"messages","account",c.accountId(),"identity",c.ownUsername(),
                "display",display,"thread",thread,"before",java.util.Objects.toString(cursor,""),"anchor",java.util.Objects.toString(anchor,"")));
    }

    com.linkmind.channel.ChannelEndpoint.Content media(Connection c,String thread,String message,String revision) {
        if (!authorised(c.ownerId()) || !accepts(c.accountId())) throw new IllegalArgumentException();
        var data=call(Map.of("op","media","thread",thread,"message",message,"mediaRevision",revision,
                "account",c.accountId(),"identity",c.ownUsername()));
        var file=DouyinMessage.attachment(data);
        if (!thread.equals(data.path("thread").asString("")) || !message.equals(data.path("id").asString(""))
                || file==null || !accepts(c.accountId())) throw new IllegalArgumentException();
        return new com.linkmind.channel.ChannelEndpoint.Content(file,java.util.Base64.getDecoder().decode(data.path("data").asString()));
    }

    synchronized JsonNode call(Object request) { return call(request,()->false); }

    synchronized JsonNode call(Object request,java.util.function.BooleanSupplier current) {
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
            // The bridge can request one final check after composing and before pressing Enter.
            if (line.equals("{\"authorize\":true}")) {
                boolean allowed=false;
                try { allowed=current.getAsBoolean(); }
                catch (RuntimeException ignored) { /* fail closed and release the waiting editor */ }
                output.write(allowed ? "true\n" : "false\n");
                output.flush();
                line=input.readLine();
                if (line==null || line.length()>8_388_608) throw new IOException();
            }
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
        sending=OFFLINE;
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
        if (pending!=null) {
            try { FileSystemUtils.deleteRecursively(data.resolve(pending.toString())); }
            catch (IOException ignored) { /* Abandoned attempts are never reopened. */ }
            pending=null;
        }
    }

    @PreDestroy
    void close() {
        stop();
        deadlines.shutdownNow();
    }
}
