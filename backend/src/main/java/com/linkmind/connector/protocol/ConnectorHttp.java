package com.linkmind.connector.protocol;

import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One outbound boundary for MCP, the app directory, OAuth and declarative API operations. */
@Component
public class ConnectorHttp {
    public record Response(int status, Map<String, String> headers, String body) {
        @Override public String toString() { return "Response[status=" + status + "]"; }
    }

    public static final class InterruptedRequest extends IllegalArgumentException {
        InterruptedRequest(String message) { super(message); }
    }

    static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Set<String> METHODS = Set.of("GET", "POST", "DELETE", "PUT", "PATCH");
    private static final Set<String> HEADERS = Set.of("accept", "authorization", "x-api-key", "content-type",
            "mcp-session-id", "mcp-protocol-version", "mcp-method", "mcp-name", "user-agent", "x-api-signature", "x-timestamp");
    private final CloseableHttpClient client;
    private final URI replay;

    public ConnectorHttp(@Value("${linkmind.connectors.replay-origin:}") String origin) {
        replay = origin.isBlank() ? null : URI.create(origin);
        if (replay != null && (!origin.equals("http://127.0.0.1:" + replay.getPort())
                || replay.getPort() <= 0 || replay.getPort() > 65535)) {
            throw new IllegalArgumentException("回放地址必须明确指定本机 IPv4 回环端口");
        }
        var config = Http1Config.custom().setMaxHeaderCount(100).setMaxLineLength(16384).build();
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setConnectionFactory(ManagedHttpClientConnectionFactory.builder().http1Config(config).build())
                .setDnsResolver(new PublicDns())
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(4))
                        .setSocketTimeout(Timeout.ofSeconds(8)).build())
                .setMaxConnTotal(32).setMaxConnPerRoute(6).build();
        client = HttpClients.custom().setConnectionManager(manager)
                .setDefaultRequestConfig(RequestConfig.custom().setAuthenticationEnabled(false)
                        .setConnectionRequestTimeout(Timeout.ofSeconds(2))
                        .setResponseTimeout(Timeout.ofSeconds(8)).build())
                .disableCookieManagement().disableRedirectHandling().disableAutomaticRetries()
                .disableAuthCaching().disableContentCompression().build();
    }

    @PreDestroy
    public void close() throws IOException { client.close(); }

    public static URI validate(String url) { return checkedUrl(url, null, false); }

    /** A persisted endpoint never carries credentials, a query or fragment. */
    public URI endpoint(String url) { return checkedUrl(url, replay, false); }

    private static URI checkedUrl(String url, URI replay, boolean request) {
        try {
            URI uri = URI.create(url);
            if (url.length() > 16384 || uri.getRawUserInfo() != null || uri.getRawFragment() != null ||
                    !request && uri.getRawQuery() != null || uri.getPort() == 0 || uri.getPort() > 65535 ||
                    uri.getHost() == null || uri.getHost().length() > 253 || !uri.normalize().equals(uri)) throw new IllegalArgumentException();
            if (replay != null && replay.getScheme().equals(uri.getScheme()) &&
                    replay.getRawAuthority().equals(uri.getRawAuthority())) return uri;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            // Use DNS names with a genuine TLD. This also excludes numeric and scoped IP literals.
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !host.matches("[a-z0-9.-]+[.][a-z][a-z0-9-]*")
                    || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal"))
                throw new IllegalArgumentException();
            return uri;
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("请使用公开 HTTPS 服务地址，凭据须单独提供");
        }
    }

    /** Resolve and filter inside the connection manager, so the socket uses the very addresses checked. */
    private final class PublicDns implements DnsResolver {
        @Override public InetAddress[] resolve(String host) throws UnknownHostException {
            var addresses = InetAddress.getAllByName(host);
            if (replay != null && replay.getHost().equals(host)) return addresses;
            for (var addr : addresses) {
                if (!isPublic(addr)) throw new UnknownHostException();
            }
            return addresses;
        }
        @Override public String resolveCanonicalHostname(String host) { return host; }
    }

    static boolean isPublic(InetAddress ip) {
        if (ip.isLoopbackAddress() || ip.isAnyLocalAddress() || ip.isMulticastAddress()
                || ip.isLinkLocalAddress() || ip.isSiteLocalAddress()) return false;
        byte[] b = ip.getAddress();
        int first = Byte.toUnsignedInt(b[0]), second = Byte.toUnsignedInt(b[1]), third = Byte.toUnsignedInt(b[2]);
        if (b.length == 16) {
            // Global unicast only. Exclude transition, protocol assignment and documentation ranges.
            return first >= 32 && first <= 63 && !(first == 32 && (second == 2 ||
                    second == 1 && (third <= 1 || third == 13 && b[3] == (byte) 184)))
                    && !(first == 63 && second == 255);
        }
        return first != 0 && first < 224 && !(first == 100 && second >= 64 && second < 128) &&
                !(first == 192 && (second == 0 || second == 88 && third == 99)) &&
                !(first == 198 && (second == 18 || second == 19 || second == 51 && third == 100)) &&
                !(first == 203 && second == 0 && third == 113);
    }

    public Response send(String method, String url, Map<String, String> headers, String body) {
        return send(method, url, headers, body, ConnectorHttp::readText, 12_000);
    }

    /** All bodies, including slow streams, are bounded before conversion to text. */
    public Response sendLimited(String method,String url,Map<String,String> headers,String body,int bytes,long millis) {
        if (bytes<1 || bytes>16*1024*1024) throw new IllegalArgumentException("response_size");
        return send(method,url,headers,body,(input,type)->{
            byte[] raw=input.readNBytes(bytes+1);
            if (raw.length>bytes) throw new IOException("Response exceeds limit");
            return new String(raw,StandardCharsets.UTF_8);
        },millis);
    }

    @FunctionalInterface
    public interface Guard {
        Response exchange(java.util.function.Supplier<Response> request);
    }

    @FunctionalInterface
    interface Reader {
        String read(InputStream input, String contentType) throws IOException;
    }

    Response send(String method, String url, Map<String, String> headers, String body,
                  Reader reader, long millis) {
        if (!METHODS.contains(method) || millis <= 0) throw new IllegalArgumentException("请求无效或已超时");
        var request = new HttpUriRequestBase(method, checkedUrl(url, replay, true));
        headers.forEach((key, value) -> {
            if (!HEADERS.contains(key.toLowerCase(Locale.ROOT)) || value.length() > 16384 ||
                    value.chars().anyMatch(c -> c < 32 || c >= 127)) throw new IllegalArgumentException("连接请求头无效");
            request.setHeader(key, value);
        });
        if (body != null) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("请求内容过大");
            request.setEntity(new ByteArrayEntity(bytes, null));
        }
        // Idle read timeouts alone don't bound DNS or a stream of heartbeats.
        FutureTask<Response> exchange = new FutureTask<>(() -> execute(request, reader));
        Thread.startVirtualThread(exchange);
        try {
            return exchange.get(Math.min(millis, 12_000), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | InterruptedException ex) {
            request.cancel();
            exchange.cancel(true);
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new InterruptedRequest("连接请求中断或超时，操作结果待核对");
        } catch (ExecutionException ex) {
            // Transport exceptions can include endpoints, query parameters or credentials.
            throw new InterruptedRequest("连接请求未完成，请核对服务地址、响应格式及网络状态");
        }
    }

    private Response execute(HttpUriRequestBase request, Reader reader) throws IOException {
        long started=System.nanoTime();
        Response completedStream=null;
        try (ClassicHttpResponse response = client.executeOpen(null, request, null)) {
            var headers = new HashMap<String, String>();
            for (var header : response.getHeaders()) {
                headers.put(header.getName().toLowerCase(Locale.ROOT), header.getValue());
            }
            String body = "";
            if (response.getEntity() != null) {
                boolean consumed=false;
                try {
                    String contentType = headers.getOrDefault("content-type", "");
                    var stream = response.getEntity().getContent();
                    body = response.getCode() / 100 == 2 ? reader.read(stream, contentType) : readText(stream, contentType);
                    consumed=!contentType.toLowerCase(Locale.ROOT).startsWith("text/event-stream");
                    // Closing a cancelled chunked stream can try to drain the already closed socket.
                    // Preserve only a reply the reader has finished, never a partial event.
                    if (!consumed) completedStream=new Response(response.getCode(),Map.copyOf(headers),body);
                } finally {
                    // Avoid draining a still-open event stream or a body exceeding the limit.
                    if (!consumed) request.cancel();
                }
            }
            return completedStream!=null ? completedStream : new Response(response.getCode(), Map.copyOf(headers), body);
        } catch (java.net.SocketException closed) {
            if (completedStream!=null && request.isCancelled()) return completedStream;
            request.cancel();
            throw closed;
        } catch (IOException | RuntimeException error) {
            request.cancel();
            throw error;
        } finally {
            var rpc=request.getFirstHeader("Mcp-Method");
            org.slf4j.LoggerFactory.getLogger(ConnectorHttp.class).debug("connector http method={} elapsedMs={}",
                    rpc==null?request.getMethod():rpc.getValue(),(System.nanoTime()-started)/1000000);
        }
    }

    static String readText(InputStream input, String type) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("Response exceeds limit");
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
