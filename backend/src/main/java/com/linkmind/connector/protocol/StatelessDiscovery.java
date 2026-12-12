package com.linkmind.connector.protocol;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import com.linkmind.connector.protocol.ConnectorTransport.Tool;

/** Only stateless directory requests share a flight. Results never contain a session or token. */
final class StatelessDiscovery {
    private record Key(String endpoint,String connectionVersion,String credentialDigest) {}
    private record Directory(List<Tool> tools,long expires) {}
    private final Map<Key,CompletableFuture<List<Tool>>> pending=new ConcurrentHashMap<>();
    private final Map<Key,Directory> recent=Collections.synchronizedMap(new LinkedHashMap<>(16,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Key,Directory> entry) { return size()>16; }
    });

    List<Tool> load(String endpoint,String version,String credential,McpSession session) {
        var key=new Key(endpoint,version,fingerprint(credential));
        var cached=recent.get(key);
        if (cached!=null && cached.expires()>System.nanoTime()) return cached.tools();
        var result=new CompletableFuture<List<Tool>>();
        var running=pending.putIfAbsent(key,result);
        if (running!=null) {
            try { return running.get(24,TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("目录读取已中断");
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof RuntimeException error) throw error;
                throw new IllegalStateException("目录读取失败");
            } catch (TimeoutException timeout) {
                throw new IllegalStateException("等待目录超时");
            }
        }
        try {
            var tools=session.listTools();
            if (session.freshUntil()>System.nanoTime()) recent.put(key,new Directory(tools,session.freshUntil()));
            pending.remove(key,result);
            result.complete(tools);
            return tools;
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
            throw failure;
        } finally {
            pending.remove(key,result);
        }
    }

    private static String fingerprint(String token) {
        if (token==null) return "";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
