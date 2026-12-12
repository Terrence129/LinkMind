package com.linkmind.connector.catalog;

import com.linkmind.connector.Connections;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import static com.linkmind.connector.Connections.*;

/** Adapted from Hermes dispatch_tool_search. Sources share a bounded result page, never authority. */
@Component
public class ConnectorDirectory {
    private final Connections connections;
    private final AppCatalog catalog;
    private final ObjectMapper json;
    private final boolean remote;

    public ConnectorDirectory(Connections connections,AppCatalog catalog,ObjectMapper json,
                       @Value("${LINKMIND_CONNECTOR_AGENT_REGISTRY:false}") boolean remote) {
        this.connections=connections;
        this.catalog=catalog;
        this.json=json;
        this.remote=remote;
    }

    private record Hit(int score,ObjectNode value) {}

    private static int score(String query,String text) {
        String lower=text.toLowerCase(Locale.ROOT);
        if (query.isEmpty()) return 1;
        if (lower.contains(query)) return 100;
        return (int) Arrays.stream(query.split("\\s+")).filter(s->!s.isBlank() && lower.contains(s)).count();
    }

    public JsonNode search(String owner,String raw,int offset) {
        check(raw!=null && raw.length()<=160 && offset>=0 && offset<=100000);
        String query=raw.strip().toLowerCase(Locale.ROOT);
        var hits=new ArrayList<Hit>();
        for (var a:connections.list(owner)) {
            String label=a.name()+" "+a.account();
            if (!"READY".equals(a.status())) {
                int score=score(query,label);
                if (score>0) hits.add(new Hit(score,json.createObjectNode().put("account",label).put("status",a.status())));
                continue;
            }
            var grants=new HashSet<>(a.allowed());
            for (int i=0;i<a.tools().size();i++) {
                var t=a.tools().get(i);
                if (!grants.contains(t.name())) continue;
                String description=Objects.toString(t.description(),"");
                int score=score(query,label+" "+t.name()+" "+description);
                if (score>0) hits.add(new Hit(score,json.createObjectNode().put("account",label)
                        .put("endpoint",a.endpoint()).put("name",t.name()).put("id",key(a,i))
                        .put("description",clip(description,180)).put("automaticRead",a.automatic().contains(t.name()))));
            }
        }
        var out=json.createObjectNode();
        var tools=out.putArray("tools");
        hits.stream().sorted(Comparator.comparingInt(Hit::score).reversed()).skip(offset).limit(10)
                .forEach(h -> tools.add(h.value()));
        if (hits.size()>offset+10) out.put("nextOffset",offset+10);
        var apps=out.putArray("candidates");
        if (offset==0) {
            try {
                var found=catalog.search(raw,remote && hits.isEmpty() && !query.isEmpty());
                found.apps().stream().limit(6).forEach(a->apps.addObject().put("appId",a.id()).put("name",a.name())
                        .put("source",a.provider()).put("description",clip(a.description(),160)));
                if (found.warning()!=null) out.put("warning",found.warning());
            } catch (RuntimeException unavailable) {
                out.put("warning","应用目录暂不可用，已连接的工具仍可使用");
            }
        }
        return out;
    }

    public static String clip(String text,int limit) {
        if (text==null) return "";
        return text.codePointCount(0,text.length())<=limit?text:text.substring(0,text.offsetByCodePoints(0,limit))+"…";
    }
}
