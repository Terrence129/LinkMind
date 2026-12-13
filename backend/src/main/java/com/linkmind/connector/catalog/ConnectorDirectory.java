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

    private record Hit(boolean suppliesInput,int score,ObjectNode value) {}

    private record IndexKey(String owner,UUID id,long version) {}
    private record IndexedTool(int index,String name,String words,String text) {}
    private final Map<IndexKey,List<IndexedTool>> prepared=Collections.synchronizedMap(new LinkedHashMap<>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<IndexKey,List<IndexedTool>> eldest) { return size()>64; }
    });

    private List<IndexedTool> index(String owner,View a) {
        var key=new IndexKey(owner,a.id(),a.version());
        var existing=prepared.get(key);
        if (existing!=null) return existing;
        var entries=new ArrayList<IndexedTool>();
        int size=0;
        for (int i=0;i<a.tools().size();i++) {
            var tool=a.tools().get(i);
            String name=tool.name().toLowerCase(Locale.ROOT);
            String text=(a.name()+" "+a.account()+" "+name+" "+tool.description()).toLowerCase(Locale.ROOT);
            size+=text.length();
            entries.add(new IndexedTool(i,name,name.replace('_',' '),text));
        }
        var result=List.copyOf(entries);
        if (size<=262144) prepared.put(key,result);
        return result;
    }

    private static int score(String query,String lower) {
        if (query.isEmpty()) return 1;
        if (lower.contains(query)) return 100;
        return (int) Arrays.stream(query.split("\\s+")).filter(s->!s.isBlank() && lower.contains(s)).count();
    }

    public JsonNode search(String owner,String raw,int offset) {
        check(raw!=null && raw.length()<=160 && offset>=0 && offset<=100000);
        String query=raw.strip().toLowerCase(Locale.ROOT);
        var hits=new ArrayList<Hit>();
        var out=json.createObjectNode();
        var inventory=query.isEmpty() && offset==0 ? out.putArray("connections") : null;
        for (var a:connections.list(owner)) {
            if (inventory!=null) inventory.addObject().put("name",a.name()).put("kind",a.kind())
                    .put("status",a.status()).put("grantedTools",a.allowed().size());
            String label=a.name()+" "+a.account();
            if (!"READY".equals(a.status())) {
                int score=score(query,label.toLowerCase(Locale.ROOT));
                if (score>0) hits.add(new Hit(false,score,json.createObjectNode().put("account",label).put("status",a.status()).put("detail",a.error())));
                continue;
            }
            var grants=new HashSet<>(a.allowed());
            var entries=index(owner,a);
            // A search hit can require an identifier supplied by another read on the same grant.
            var inputs=new LinkedHashSet<String>();
            for (var entry:entries) {
                var tool=a.tools().get(entry.index());
                if (!grants.contains(tool.name()) || query.isEmpty() || score(query,entry.text())==0) continue;
                for (var field:tool.inputSchema().path("required")) {
                    String name=field.asString("").toLowerCase(Locale.ROOT);
                    if (name.length()>=3 && inputs.size()<32) inputs.add(name);
                }
            }
            for (var entry:entries) {
                int i=entry.index();
                var t=a.tools().get(i);
                if (!grants.contains(t.name())) continue;
                String description=Objects.toString(t.description(),"");
                int score=score(query,entry.text());
                int rank=score+score(query,entry.words())*2+score(query,entry.name())*3;
                boolean related=false;
                if (!inputs.isEmpty() && t.readOnly() && t.inputSchema().path("required").isEmpty()) {
                    String metadata=entry.name()+" "+description.toLowerCase(Locale.ROOT);
                    related=inputs.stream().anyMatch(metadata::contains);
                }
                if (related || rank>0) hits.add(new Hit(related,rank,
                        json.createObjectNode().put("account",label)
                        .put("endpoint",a.endpoint()).put("name",t.name()).put("id",key(a,i))
                        .put("description",clip(description,180)).put("automaticRead",a.automatic().contains(t.name()))));
            }
        }
        var tools=out.putArray("tools");
        hits.stream().sorted(Comparator.comparing(Hit::suppliesInput).thenComparingInt(Hit::score).reversed()).skip(offset).limit(10)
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
