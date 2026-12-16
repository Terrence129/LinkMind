package com.linkmind.connector.catalog;

import com.linkmind.connector.protocol.ConnectorHttp;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.nio.file.attribute.FileTime;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Search returns public descriptions, never a grant. Only an explicit registry search leaves this process. */
@Component
public class AppCatalog {
    public record App(String id, String name, String description, String endpoint, String provider) {}
    public record Service(String id,String name,String endpoint,String description) {}
    public record Bundle(String id,String name,List<Service> services,boolean codeZero) {}
    private final Map<String,Bundle> groups=new LinkedHashMap<>();

    public List<Bundle> bundles() { return groups.values().stream().distinct().toList(); }
    public Bundle bundle(String service) { return groups.get(service); }

    public record Results(List<App> apps, String warning) {}
    private record Candidate(App app, Instant expires) {}

    private static final String REGISTRY = "https://registry.modelcontextprotocol.io/v0.1/servers";
    private static final int LIMIT = 50;
    private final ConnectorHttp http;
    private final ObjectMapper json;
    private final String file;
    private final Set<String> requiredClients = new LinkedHashSet<>();

    public Set<String> requiredClients() { return Set.copyOf(requiredClients); }

    private final Map<String, App> bundled = new LinkedHashMap<>();
    private record Directory(Map<String,App> apps, FileTime updated, String warning) {}
    private Directory current;
    private final Map<String, Candidate> found = new LinkedHashMap<>();

    public AppCatalog(ConnectorHttp http, ObjectMapper json,
                      @Value("${LINKMIND_CONNECTOR_CATALOG:}") String file) {
        this.http = http;
        this.json = json;
        this.file = file;
        try (var in = new ClassPathResource("connectors/applications.json").getInputStream()) {
            var rows = json.readTree(in);
            load(bundled, rows, "预置目录");
            for (var row : rows) {
                if (row.path("requiresOAuthClient").asBoolean(false))
                    requiredClients.add(row.path("endpoint").asString());
            }
        } catch (IOException | RuntimeException invalid) {
            bundled.clear();
        }
        loadBundles();
        this.current = new Directory(bundled, null, null);
    }

    // The bundle fixes only the trusted targets. The service supplies its own tools and schemas.
    private void loadBundles() {
        try (var in=new ClassPathResource("connectors/bundles.json").getInputStream()) {
            for (var group:json.readTree(in)) {
                String id=group.path("id").asString();
                String name=group.path("name").asString();
                String origin=group.path("origin").asString();
                var services=new java.util.ArrayList<Service>();
                for (var row:group.path("services")) {
                    String key=id+"-"+row.path("id").asString();
                    String path=row.path("path").asString();
                    if (!path.isEmpty() && !path.startsWith("/")) throw new IllegalStateException("服务路径无效");
                    String url=http.endpoint(origin+path).toString();
                    var service=new Service(key,row.path("name").asString(),url,row.path("description").asString());
                    services.add(service);
                    var app=new App(key,name+" · "+service.name(),service.description(),url,"预置目录");
                    if (bundled.putIfAbsent(key,app)!=null) throw new IllegalStateException("重复的服务标识");
                }
                var bundle=new Bundle(id,name,List.copyOf(services),group.path("codeZero").asBoolean(false));
                for (var service:services) groups.put(service.id(),bundle);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("预置服务配置读取失败",failure);
        }
    }

    // A missing or malformed optional catalog only removes those entries. Never resolve a card
    // against stale file contents after an operator withdraws an endpoint.
    private synchronized Directory directory() {
        if (file.isBlank()) return current;
        try {
            Path path = Path.of(file);
            FileTime updated = Files.getLastModifiedTime(path);
            if (updated.equals(current.updated())) return current;
            if (!Files.isRegularFile(path) || Files.size(path)>32L*1024*1024) throw new IOException();
            try (var extra = Files.newInputStream(path)) {
                var combined = new LinkedHashMap<>(bundled);
                load(combined, json.readTree(extra), "配置目录");
                current = new Directory(Collections.unmodifiableMap(combined),updated,null);
            }
        } catch (IOException | RuntimeException invalid) {
            current = new Directory(bundled,null,"扩展目录未加载，请核对文件、重复标识和服务地址。");
        }
        return current;
    }

    private void load(Map<String,App> entries, JsonNode rows, String source) {
        if (!rows.isArray()) throw new IllegalArgumentException();
        for (var row : rows) {
            var id = row.path("id").asString("");
            var name = row.path("name").asString("");
            var description = row.path("description").asString("");
            var endpoint = row.path("endpoint").asString("");
            if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}") || id.startsWith("registry-")
                    || name.isBlank() || name.length() > 200 || description.length() > 1000 || endpoint.length() > 2048)
                throw new IllegalArgumentException();
            http.endpoint(endpoint);
            if (entries.putIfAbsent(id, new App(id, name, description, endpoint, source)) != null)
                throw new IllegalArgumentException();
        }
    }

    public Results search(String query, boolean remote) {
        String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
        if (q.length() > 200) throw new IllegalArgumentException("请缩短应用搜索词");
        var candidates = new LinkedHashMap<String,App>();
        var directory = directory();
        directory.apps().values().stream()
                .filter(a -> q.isEmpty() || (a.name()+" "+a.id()+" "+a.description()).toLowerCase(Locale.ROOT).contains(q))
                .sorted(Comparator.comparing(a -> !a.id().equalsIgnoreCase(q) && !a.name().equalsIgnoreCase(q)))
                .limit(LIMIT + 1).forEach(a -> candidates.putIfAbsent(a.endpoint(),a));
        String warning = null;
        if (remote) {
            if (q.codePointCount(0, q.length()) < 3) {
                warning = "搜索公共 MCP Registry 需要至少三个字符，当前只展示本地目录。";
            } else {
                try {
                    warning = registry(q, candidates);
                } catch (RuntimeException failure) {
                    warning = "公共 MCP Registry 暂时无法完整查询，仍可使用已列出的应用。";
                }
            }
        }
        if (warning == null && candidates.size() > LIMIT) warning = "仅显示前 50 项，请输入更具体的名称。";
        if (bundled.isEmpty()) warning = "预置应用目录未加载。" + (warning==null ? "" : warning);
        if (directory.warning()!=null) warning = directory.warning() + (warning==null ? "" : warning);
        return new Results(candidates.values().stream().limit(LIMIT).toList(), warning);
    }

    // Keep the registry's publisher namespace visible. An "active" listing does not establish service ownership.
    private String registry(String q, Map<String,App> candidates) {
        String url = REGISTRY + "?version=latest&limit=50&search=" + URLEncoder.encode(q, UTF_8);
        var response = http.send("GET", url, Map.of("Accept", "application/json"), null);
        if (response.status()!=200) throw new IllegalArgumentException();
        JsonNode result = json.readTree(response.body());
        if (!result.path("servers").isArray()) throw new IllegalArgumentException();
        for (var item : result.path("servers")) {
            var meta = item.path("_meta").path("io.modelcontextprotocol.registry/official");
            if (!"active".equals(meta.path("status").asString("")) || !meta.path("isLatest").asBoolean(true)) continue;
            var server = item.path("server");
            String publisher = server.path("name").asString("");
            if (publisher.isBlank() || publisher.length() > 200 || !server.path("remotes").isArray()) continue;
            for (var remote : server.path("remotes")) {
                if (!"streamable-http".equals(remote.path("type").asString(""))) continue;
                var urlText = remote.path("url").asString("");
                if (urlText.length() > 2048 || candidates.containsKey(urlText)) continue;
                try {
                    ConnectorHttp.validate(urlText);
                } catch (IllegalArgumentException unsupported) {
                    continue;
                }
                var title = server.path("title").asString("");
                var label = title.isBlank() || title.length() > 200 ? publisher : title;
                var summary = server.path("description").asString("");
                var id = "registry-" + UUID.nameUUIDFromBytes((publisher + "\n" + urlText).getBytes(UTF_8));
                var app = new App(id, label, summary.substring(0,Math.min(500,summary.length())),urlText,
                        "MCP Registry · " + publisher);
                candidates.put(urlText, app);
                remember(app);
                if (candidates.size() > LIMIT) break;
            }
            if (candidates.size() > LIMIT) break;
        }
        return result.path("metadata").path("nextCursor").asString("").isBlank()
                ? null : "公共目录还有更多结果，请缩小搜索范围。";
    }

    private synchronized void remember(App app) {
        found.remove(app.id());
        if (found.size() >= 2000) found.remove(found.keySet().iterator().next());
        found.put(app.id(), new Candidate(app, Instant.now().plusSeconds(1800)));
    }

    public synchronized App require(String id) {
        var app = directory().apps().get(id);
        if (app != null) return app;
        var candidate = found.get(id);
        if (candidate != null && candidate.expires().isAfter(Instant.now())) return candidate.app();
        throw new IllegalArgumentException("应用已下架或搜索结果已过期，请重新搜索并核对来源");
    }
}
