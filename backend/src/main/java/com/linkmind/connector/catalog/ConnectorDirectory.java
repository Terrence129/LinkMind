package com.linkmind.connector.catalog;

import com.linkmind.connector.Connections;
import com.linkmind.connector.protocol.ConnectorTransport.Tool;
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
        return search(owner,raw,offset,account,"");
    }

    public JsonNode search(String owner,String raw,int offset,String account,String request) {
        check(raw!=null && raw.length()<=160 && offset>=0 && offset<=100000 && account.length()<=160);
        String query=raw.strip().toLowerCase(Locale.ROOT);
        var out=json.createObjectNode();
        var tools=out.putArray("tools");
        var all=connections.forAgent(owner,false);
        var accounts=all.stream().filter(a->account.isBlank()
                || a.account().equals(account) || a.id().toString().equals(account)).toList();
        // Exact account labels and IDs take precedence over a source name from the discovery surface.
        if (accounts.isEmpty() && !account.isBlank())
            accounts=all.stream().filter(a->a.name().equalsIgnoreCase(account)
                    || catalog.matches(a.serviceId(),account)).toList();
        boolean single=!account.isBlank() && accounts.size()==1 && "READY".equals(accounts.getFirst().status());
        if (query.isEmpty()) {
            var inventory=out.putArray("connections");
            // One entry per connected account. A shared secret never becomes an execution key.
            var groups=new LinkedHashMap<UUID,List<View>>();
            for (var a:accounts) groups.computeIfAbsent(a.credentialId()==null?a.id():a.credentialId(),
                    ignored->new ArrayList<>()).add(a);
            // Scoping by app also supports access questions across multiple accounts. Use a page-wide cap.
            int remaining=account.isBlank()?640:6000;
            for (var group:groups.values().stream().skip(offset).limit(20).toList()) {
                var a=group.getFirst();
                var row=inventory.addObject().put("name",connections.application(a)).put("account",a.account()).put("kind",a.kind())
                        .put("status",group.stream().allMatch(v->v.status().equals(a.status()))?a.status():"PARTIAL")
                        .put("grantedTools",group.stream().filter(v->"READY".equals(v.status())).mapToInt(v->v.allowed().size()).sum())
                        .put("automaticReads",group.stream().filter(v->"READY".equals(v.status())).mapToInt(v->v.automatic().size()).sum());
                if (catalog.bundle(a.serviceId())!=null) {
                    var states=row.putObject("services");
                    group.forEach(v->states.put(v.name(),v.status()));
                }
                if (remaining>0 && (!account.isBlank() || row.path("grantedTools").asInt()<=8)) {
                    var summary=row.putArray("operations");
                    for (var v:group) {
                        if (!"READY".equals(v.status())) continue;
                        var allowed=new HashSet<>(v.allowed());
                        for (var t:v.tools()) {
                            if (!allowed.contains(t.name())) continue;
                            var label=t.name()+" "+clip(t.description(),32);
                            remaining-=label.length();
                            if (remaining<0) break;
                            summary.add(label);
                        }
                        if (remaining<0) break;
                    }
                    if (summary.size()<row.path("grantedTools").asInt()) row.put("partialList",true);
                }
            }
            if (groups.size()>offset+20) out.put("nextOffset",offset+20);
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
                    entries=ToolSearch.index(a,catalog);
                    if (entries.stream().mapToInt(e->e.terms().size()).sum()<=16384) prepared.put(k,entries);
                }
                sources.put(a,entries);
            } else if ((a.name()+" "+a.account()).toLowerCase(Locale.ROOT).contains(query)) inactive.add(a);
        }
        // Distinguish the authorized inventory from this page of search matches.
        out.put("grantedTools",sources.keySet().stream().mapToInt(a->a.allowed().size()).sum());
        var hits=ToolSearch.rank(query,sources,request);
        if (!hits.isEmpty()) out.put("selection","候选是备选项。只选能按用户给定范围直接回答的最小集合。每个所求结果只用一个匹配工具，已知参数直接传入。");
        hits.stream().skip(offset).limit(10).forEach(hit->{
            var a=hit.view();
            var t=a.tools().get(hit.index());
            var row=tools.addObject().put("app",a.name()).put("account",a.account())
                    .put("name",t.name()).put("description",clip(catalog.description(a.serviceId(),t.name(),t.description()),180));
            // An unscoped search can locate alternatives, but must not nominate them for execution.
            if (ambiguous(sources.keySet(),a,t.name())) {
                out.put("accountScope","Only select accounts requested by the user. Resolve ambiguity with the user before reading records.");
                boolean unique=all.stream().noneMatch(b->b!=a && b.account().equals(a.account()));
                if (!unique) row.put("endpoint",a.endpoint());
                row.putObject("connector_describe").put("id",descriptor(a,t));
                row.putObject("connector_search").put("account",unique?a.account():a.id().toString())
                        .put("query",t.name()).put("offset",0);
                return;
            }
            row.put("id",key(a,hit.index()));
            if (a.automatic().contains(t.name())) row.put("automaticRead",true);
            if (!hit.nominate()) row.put("deferred",true);
            if (tools.size()<=5) {
                var inputs=inputs(a,t);
                if (!inputs.isEmpty()) row.set("inputs",inputs);
            }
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
            sources.keySet().stream().map(connections::application).distinct().sorted().limit(20).forEach(available::add);
        }
        if ((hits.isEmpty()?inactive.size():hits.size())>offset+10) out.put("nextOffset",offset+10);
        var apps=out.putArray("candidates");
        if (offset==0 && account.isBlank()) {
            try {
                var found=catalog.search(raw,remote && hits.isEmpty());
                var endpoints=new HashSet<String>();
                var servicesInUse=new HashSet<String>();
                for (var a:all) {
                    if ("MCP".equals(a.kind())) endpoints.add(a.endpoint());
                    if (a.serviceId()!=null) servicesInUse.add(a.serviceId());
                }
                for (var app:found.apps()) {
                    var group=catalog.bundle(app.id());
                    if (group==null) {
                        if (!endpoints.contains(app.endpoint()))
                            apps.addObject().put("appId",app.id()).put("name",app.name())
                                .put("source",app.provider()).put("description",clip(app.description(),160));
                    } else {
                        var missing=group.services().stream().filter(service->!servicesInUse.contains(service.id())).toList();
                        if (!missing.isEmpty()) {
                            var services=apps.addObject().put("name",group.name()).put("source",app.provider()).putArray("services");
                            missing.forEach(service->services.addObject().put("appId",service.id()).put("name",service.name())
                                    .put("description",clip(service.description(),160)));
                        }
                    }
                    if (apps.size()==6) break;
                }
                if (found.warning()!=null) out.put("warning",found.warning());
            } catch (RuntimeException unavailable) {
                out.put("warning","应用目录暂不可用，已连接的工具仍可使用");
            }
        }
        return out;
    }

    // Enough detail to compare close alternatives without running one to discover its contract.
    // Omit defaults: a provider example is not the user's object, period or scope.
    private JsonNode inputs(View account,Tool tool) {
        var inputs=json.createObjectNode();
        int budget=480;
        for (var field:tool.inputSchema().path("properties").properties()) {
            String key=field.getKey();
            if (key.length()>80) continue;
            var p=field.getValue();
            String note=catalog.parameterNote(account.serviceId(),key,p);
            String kind=p.path("type").asString("");
            var choices=p.path("enum");
            if (choices.isArray() && choices.size()<=12) {
                String values=choices.toString();
                if (values.length()<=120) kind=values;
            }
            String hint=(kind+" "+(note.isBlank()?clip(p.path("description").asString(""),100):note)).strip();
            if (hint.isEmpty()) continue;
            budget-=key.length()+hint.length();
            if (budget<0) break;
            inputs.put(key,hint);
        }
        return inputs;
    }

    private JsonNode preview(View account) {
        return json.valueToTree(account.allowed().stream().limit(32).toList());
    }

    public static boolean ambiguous(Collection<View> accounts,View source,String tool) {
        return accounts.stream().anyMatch(other->!other.id().equals(source.id())
                && (other.name().equals(source.name()) || other.appScope().equals(source.appScope()))
                && other.allowed().contains(tool));
    }

    public static String clip(String text,int limit) {
        if (text==null) return "";
        return text.codePointCount(0,text.length())<=limit?text:text.substring(0,text.offsetByCodePoints(0,limit))+"…";
    }
}
