package com.linkmind.channel.wechat;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.file.StandardCopyOption.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** The controller key is private to this instance. Requests from WechatClient use a scoped key. */
final class WechatProcess implements AutoCloseable, WechatHost.Service {
    private final ObjectMapper json;
    private final Process child;
    private final String key=UUID.randomUUID().toString()+UUID.randomUUID();
    private String base;
    private String generation;
    private String server;
    private final Path data;

    static boolean installed() {
        return WechatProcess.class.getResource("/wechat/manifest.properties")!=null;
    }

    static Path directory(Path path) throws IOException {
        Files.createDirectories(path,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        if (Files.isSymbolicLink(path)) throw new IOException();
        Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rwx------"));
        return path.toRealPath();
    }

    private static InputStream resource(String name) throws IOException {
        var stream=WechatProcess.class.getResourceAsStream("/wechat/"+name);
        if (stream==null) throw new IOException("Missing WeChat bundle");
        return stream;
    }

    private static Path extract(Path root) throws IOException {
        var manifest=new Properties();
        try (var stream=resource("manifest.properties")) { manifest.load(stream); }
        if (!"Mac OS X".equals(System.getProperty("os.name")) || !"aarch64".equals(System.getProperty("os.arch"))
                || !"95a1232ed4e0a531cbe1a45596921816dfe2ba66".equals(manifest.getProperty("commit"))
                || !"9d50d57affba6c78b358bdd0af170c17f2d5340d83d401e6e21fe02baac26418".equals(manifest.getProperty("lock"))
                || !"e51df5b1c79ff3b631c88cb66773eca3938034a040aa55e279ee4af1a341c223".equals(manifest.getProperty("patch")))
            throw new IOException("Unsupported WeChat bundle");
        Path bin=Files.createTempDirectory(directory(root.resolve("runtime")),"bin-");
        try {
            for (String name:List.of("wx","ffmpeg","ffprobe")) extractFile(bin,name,manifest.getProperty(name));
            return bin;
        } catch (IOException | RuntimeException failure) {
            org.springframework.util.FileSystemUtils.deleteRecursively(bin);
            throw failure;
        }
    }

    static void extractFile(Path bin,String name,String expected) throws IOException {
        Path path=bin.resolve(name);
        try (var input=resource(name)) {
            var digest=MessageDigest.getInstance("SHA-256");
            Files.copy(new java.security.DigestInputStream(input,digest),path);
            if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) throw new IOException();
            Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("r-x------"));
        } catch (java.security.NoSuchAlgorithmException failure) { throw new IOException(failure); }
    }

    private final Path bin;
    WechatProcess(ObjectMapper json,Path root,Path directory,String expected) throws IOException {
        this.json=json;
        data=directory(directory);
        bin=extract(root);
        try { child=start(); }
        catch (IOException | RuntimeException failure) {
            org.springframework.util.FileSystemUtils.deleteRecursively(bin);
            throw failure;
        }
        try {
            handshake(expected);
        } catch (Exception failure) {
            close();
            throw new IOException("WeChat startup failed",failure);
        }
    }

    private Process start() throws IOException {
        Path config=bin.resolve("server.toml");
        Files.writeString(config,"schemaVersion = 1\n",StandardOpenOption.CREATE_NEW);
        var pb=new ProcessBuilder(bin.resolve("wx").toString(),"serve","--json","--exit-with-parent",
                "--listen","127.0.0.1:0","--data-dir",data.toString(),"--server-config",config.toString(),"--token-stdin");
        pb.directory(data.toFile()).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.environment().clear();
        pb.environment().put("HOME",data.toString());
        pb.environment().put("PATH",bin.toString());
        pb.environment().put("TMPDIR",directory(bin.resolve("tmp")).toString());
        return pb.start();
    }

    private void handshake(String expected) throws Exception {
        // A port is trusted only after the owned child has bound it and reported readiness.
        var ready=new CompletableFuture<JsonNode>();
        Thread.startVirtualThread(()->{
            try (var reader=child.errorReader(UTF_8)) {
                String line;
                while ((line=reader.readLine())!=null) {
                    if (ready.isDone() || line.length()>8192 || !line.startsWith("{")) continue;
                    try {
                        var event=json.readTree(line);
                        if ("ready".equals(event.path("state").asString(""))) ready.complete(event);
                    } catch (RuntimeException ignored) { }
                }
            } catch (IOException ignored) { }
            ready.completeExceptionally(new IOException("WeChat stopped"));
        });
        try (var input=child.getOutputStream()) { input.write((key+"\n").getBytes(UTF_8)); }
        var info=ready.get(22,TimeUnit.SECONDS);
        String address=info.path("listen").asString("");
        if (!address.matches("127\\.0\\.0\\.1:[1-9][0-9]{0,4}")) throw new IOException();
        base="http://"+address+"/v1";
        server=info.path("serverId").asString("");
        if (server.isBlank() || expected!=null && !expected.equals(server)) throw new IOException();
        var status=get("/status");
        generation=status.path("ownershipGeneration").asString("");
        var version=status.path("version");
        var caps=new HashSet<String>();
        version.path("capabilities").forEach(x->caps.add(x.asString()));
        if (generation.isBlank() || !matches(status) || !"4.7.1".equals(version.path("version").asString(""))
                || !"native".equals(version.path("backend").asString(""))
                || !"aarch64-apple-darwin".equals(version.path("target").asString(""))
                || !caps.containsAll(List.of("events","text-send","native-login","scoped-tokens","serve-exit-with-parent")))
            throw new IOException();
        for (var token:get("/tokens").path("items"))
            if (!token.path("revoked").asBoolean(false)) throw new IOException("Unrevoked credentials");
    }

    private boolean matches(JsonNode status) {
        return child.pid()==status.path("pid").asLong(-1) && server.equals(status.path("serverId").asString(""))
                && generation.equals(status.path("ownershipGeneration").asString(""))
                && data.toString().equals(status.path("dataDir").asString(""));
    }

    public boolean alive() { return child.isAlive(); }
    public String server() { return server; }
    public String base() { return base; }
    public JsonNode call(String method,String path,Object body,String id) throws IOException {
        return json.readTree(exchange(method,path,body,id));
    }
    public byte[] exchange(String method,String path,Object body,String id) throws IOException {
        if (!alive()) throw new IOException();
        var c=(HttpURLConnection)URI.create(base+path).toURL().openConnection(Proxy.NO_PROXY);
        try {
            c.setConnectTimeout(1500);
            c.setReadTimeout(5000);
            c.setInstanceFollowRedirects(false);
            c.setRequestMethod(method);
            c.setRequestProperty("Authorization","Bearer "+key);
            if (id!=null) c.setRequestProperty("Idempotency-Key",id);
            if (body!=null) {
                byte[] bytes=json.writeValueAsBytes(body);
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(bytes.length);
                c.setRequestProperty("Content-Type","application/json");
                try (var out=c.getOutputStream()) { out.write(bytes); }
            }
            if (c.getResponseCode()/100!=2) throw new IOException("wx status "+c.getResponseCode());
            try (var input=c.getInputStream()) {
                var bytes=input.readNBytes(1048577);
                if (bytes.length>1048576) throw new IOException();
                return bytes;
            }
        } finally { c.disconnect(); }
    }

    @Override public void close() {
        try {
            if (alive() && generation!=null && matches(get("/status")))
                call("POST","/daemon/shutdown",Map.of("pid",child.pid(),"serverId",server,"ownershipGeneration",generation),null);
        } catch (Exception ignored) { }
        try {
            if (!child.waitFor(1,TimeUnit.SECONDS)) child.destroy();
            if (!child.waitFor(4,TimeUnit.SECONDS)) child.destroyForcibly().waitFor(3,TimeUnit.SECONDS);
            if (!child.isAlive()) org.springframework.util.FileSystemUtils.deleteRecursively(bin);
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (IOException ignored) { }
    }
}
