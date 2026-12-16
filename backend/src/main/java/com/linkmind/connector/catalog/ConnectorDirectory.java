package com.linkmind.connector.catalog;

import com.linkmind.connector.Connections;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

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

    private record IndexKey(String owner,UUID id,long version) {}
    private final Map<IndexKey,List<ToolSearch.Entry>> prepared=Collections.synchronizedMap(new LinkedHashMap<>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<IndexKey,List<ToolSearch.Entry>> eldest) { return size()>128; }
    });

    public JsonNode search(String owner,String raw,int offset,String account) {
        check(raw!=null && raw.length()<=160 && offset>=0 && offset<=100000 && account.length()<=160);
        String query=raw.strip().toLowerCase(Locale.ROOT);
        var out=json.createObjectNode();
        var tools=out.putArray("tools");
        var all=connections.list(owner);
        var accounts=all.stream().filter(a->account.isBlank()
                || a.account().equals(account) || a.id().toString().equals(account)).toList();
        // Exact account labels and IDs take precedence over a source name from the discovery surface.
        if (accounts.isEmpty() && !account.isBlank())
            accounts=all.stream().filter(a->a.name().equals(account)).toList();
        boolean single=!account.isBlank() && accounts.size()==1 && "READY".equals(accounts.getFirst().status());
        if (query.isEmpty()) {
            var inventory=out.putArray("connections");
            accounts.stream().skip(offset).limit(20).forEach(a->inventory.addObject()
                    .put("name",a.name()).put("account",a.account()).put("kind",a.kind())
                    .put("status",a.status()).put("grantedTools",a.allowed().size()).put("automaticReads",a.automatic().size()));
            if (accounts.size()>offset+20) out.put("nextOffset",offset+20);
            if (single && offset==0) out.set("availableTools",preview(accounts.getFirst()));
            return out;
        }
        var sources=new LinkedHashMap<View,List<ToolSearch.Entry>>();
        var inactive=new ArrayList<View>();
        for (var a:accounts) {
            if ("READY".equals(a.status())) {
                var k=new IndexKey(owner,a.id(),a.version());
                var entries=prepared.get(k);
                if (entries==null) {
                    entries=ToolSearch.index(a);
                    if (entries.stream().mapToInt(e->e.terms().size()).sum()<=16384) prepared.put(k,entries);
                }
                sources.put(a,entries);
            } else if ((a.name()+" "+a.account()).toLowerCase(Locale.ROOT).contains(query)) inactive.add(a);
        }
        var hits=ToolSearch.rank(query,sources);
        hits.stream().skip(offset).limit(10).forEach(hit->{
            var a=hit.view();
            var t=a.tools().get(hit.index());
            var row=tools.addObject().put("app",a.name()).put("account",a.account())
                    .put("name",t.name()).put("description",clip(t.description(),180));
            // An unscoped search can locate alternatives, but must not nominate them for execution.
            if (ambiguous(sources.keySet(),a,t.name())) {
                boolean unique=all.stream().noneMatch(b->b!=a && b.account().equals(a.account()));
                if (!unique) row.put("endpoint",a.endpoint());
                row.putObject("connector_describe").put("id",descriptor(a,t));
                row.putObject("connector_search").put("account",unique?a.account():a.id().toString())
                        .put("query",t.name()).put("offset",0);
                return;
            }
            row.put("endpoint",a.endpoint()).put("id",key(a,hit.index())).put("automaticRead",a.automatic().contains(t.name()));
            if (!hit.nominate()) row.put("deferred",true);
            var required=t.inputSchema().path("required");
            if (required.isArray() && !required.isEmpty()) {
                var fields=row.putArray("required");
                for (var field:required) if (fields.size()<8 && field.isString()) fields.add(clip(field.asString(),60));
            }
        });
        if (hits.isEmpty()) inactive.stream().skip(offset).limit(10).forEach(a->tools.addObject()
                .put("account",a.name()+" "+a.account()).put("status",a.status()).put("detail",a.error()));
        // Hermes deferral.py: a miss can still have connected sources. No tool IDs or schemas here.
        if (hits.isEmpty() && offset==0 && single) out.set("availableTools",preview(accounts.getFirst()));
        else if (hits.isEmpty() && offset==0 && !sources.isEmpty()) {
            var available=out.putArray("availableSources");
            sources.keySet().stream().map(View::name).distinct().sorted().limit(20).forEach(available::add);
        }
        if ((hits.isEmpty()?inactive.size():hits.size())>offset+10) out.put("nextOffset",offset+10);
        var apps=out.putArray("candidates");
        if (offset==0 && account.isBlank()) {
            try {
                var found=catalog.search(raw,remote && hits.isEmpty());
                found.apps().stream().limit(6).forEach(a->apps.addObject().put("appId",a.id()).put("name",a.name())
                        .put("source",a.provider()).put("description",clip(a.description(),160)));
                if (found.warning()!=null) out.put("warning",found.warning());
            } catch (RuntimeException unavailable) {
                out.put("warning","应用目录暂不可用，已连接的工具仍可使用");
            }
        }
        return out;
    }

    private JsonNode preview(View account) {
        return json.valueToTree(account.allowed().stream().limit(10).toList());
    }

    public static boolean ambiguous(Collection<View> accounts,View source,String tool) {
        return accounts.stream().anyMatch(other->!other.id().equals(source.id())
                && other.name().equals(source.name()) && other.allowed().contains(tool));
    }

    public static String clip(String text,int limit) {
        if (text==null) return "";
        return text.codePointCount(0,text.length())<=limit?text:text.substring(0,text.offsetByCodePoints(0,limit))+"…";
    }
}
