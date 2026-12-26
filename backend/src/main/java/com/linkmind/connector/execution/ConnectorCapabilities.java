package com.linkmind.connector.execution;

import com.linkmind.Sha256;
import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.connector.Connections;
import com.linkmind.connector.catalog.ConnectorDirectory;
import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.protocol.ConnectorTransport;
import com.linkmind.conversation.connector.ConnectorRuntime;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.function.Predicate;

@Component
@org.springframework.core.annotation.Order(org.springframework.core.Ordered.LOWEST_PRECEDENCE)
record ConnectorCapabilities(ConnectorRuntime runtime, Connections connections, AppCatalog catalog, ConnectorMapper db, ObjectMapper json,
        @Value("${linkmind.connectors.parallel-read-endpoints:}") Set<String> concurrent,
        @Value("${linkmind.connectors.eager-tools:3}") int eager,
        @Value("${linkmind.connectors.schema-characters:24000}") int characters) implements AgentTool.Provider {
    // A nomination is an index hint. Rebuild every binding from today's grant, including its version.
    public List<AgentTool> tools(AgentTool.Scope scope) {
        if (!scope.personal() && !"WORKER".equals(scope.entry())) return List.of();
        var bound=new ArrayList<AgentTool>();
        var ids=new HashMap<String,String>();
        AgentTool.Handler single=c -> runtime.batch(List.of(c),ids,Runnable::run).getFirst();
        AgentTool.Group batch=(calls,workers)->runtime.batch(calls,ids,workers);
        if ("WORKER".equals(scope.entry()) && runtime.actions().scoped(scope.conversationId()))
            return runtime.actions().hasReads(scope.conversationId())
                    ? List.of(new AgentTool(ConnectorTools.CALL,Policy.WRITE,single)) : List.of();
        if (scope.ownerIngress() && scope.personal()) {
            var turn=scope.turn().turnId();
            var review=runtime.guard().channel().reviewState(turn);
            boolean restricted=review.isPresent();
            if (restricted && Set.of("approve","cancel").contains(review.get())) {
                // A bare response may check the result or replace a cancelled proposal, never open a full owner turn.
                return List.of(new AgentTool(ConnectorTools.CALL,Policy.GATE,single));
            }
            var pending=db.hasReview(turn) ? db.reviews(scope.owner(),turn) : List.<ConnectorMapper.Operation>of();
            if (restricted || !pending.isEmpty()) {
                var options=pending.stream().map(op->{
                    var p=json.readTree(op.payload());
                    return Map.of("id",op.id(),"tool",p.path("tool").asString(),"reason",ConnectorDirectory.clip(p.path("reason").asString(),300));
                }).toList();
                bound.add(new AgentTool(ConnectorTools.decision(json.writeValueAsString(options)),
                        restricted?Policy.GATE:Policy.ALONE,single));
                if (restricted) return bound;
            }
        }
        var accounts=connections.forAgent(scope.owner(),true);
        int count=accounts.stream().mapToInt(a -> a.allowed().size()).sum();
        var selected=new LinkedHashSet<String>();
        var pages=count>eager ? db.nominations(scope.owner(),scope.turn().turnId()) : List.<ConnectorMapper.Selection>of();
        for (var page:pages) if (page.id()!=null) selected.add(page.id());
        boolean unresolved=!pages.isEmpty() && pages.stream().noneMatch(ConnectorMapper.Selection::callable);
        // Index accounts once. A large grant should cost one lookup per nomination, not one per tool.
        var grants=new HashMap<String,Connections.View>();
        for (var a:accounts) {
            grants.put(a.id()+":"+a.version(),a);
            if (count>eager || a.allowed().isEmpty()) continue;
            for (int i=0;i<a.tools().size();i++) {
                String name=a.tools().get(i).name();
                if (a.allowed().contains(name) && !ConnectorDirectory.ambiguous(accounts,a,name))
                    selected.add(Connections.key(a,i));
            }
        }
        Predicate<String> parallel=id -> {
            if (!scope.personal() || concurrent.isEmpty()) return false;
            var match=lookup(grants,id);
            return match!=null && concurrent.contains(match.account.endpoint()) && match.tool.readOnly()
                    && !match.tool.destructive() && match.account.automatic().contains(match.tool.name());
        };
        for (var def:ConnectorTools.forEntry(scope.entry())) {
            if (unresolved && def==ConnectorTools.CALL) continue;
            boolean discovery=ConnectorTools.discovery(def.name());
            bound.add(new AgentTool(ConnectorTools.sources(def,accounts,connections::application),discovery ? Policy.PARALLEL : Policy.WRITE,
                    single,discovery || def==ConnectorTools.CALL ? batch : null,
                    def==ConnectorTools.CALL ? args -> !"REVIEW".equals(args.path("risk").asString("")) && parallel.test(args.path("id").asString("")) : null));
        }
        int budget=characters;
        // Rank recent hits first. Keep the same order when the selection is unchanged.
        for (var id:selected) {
            if (bound.size()>=16) break;
            var match=lookup(grants,id);
            if (match==null) continue;
            var def=nativeTool(id,match.account,match.tool);
            if (def==null) continue;
            int size=def.parameters().toString().length()+def.description().length();
            if (size>budget) continue;
            budget-=size;
            ids.put(def.name(),id);
            boolean safe=parallel.test(id);
            bound.add(new AgentTool(def,Policy.WRITE,single,safe?batch:null,
                    safe?args -> !"REVIEW".equals(args.path("risk").asString("")):null));
        }
        return List.copyOf(bound);
    }

    private record Match(Connections.View account,ConnectorTransport.Tool tool) {}

    private static Match lookup(Map<String,Connections.View> grants,String id) {
        int colon=id.lastIndexOf(':');
        if (colon<0) return null;
        var account=grants.get(id.substring(0,colon));
        if (account==null) return null;
        int index;
        try { index=Integer.parseInt(id.substring(colon+1)); }
        catch (NumberFormatException invalid) { return null; }
        if (index<0 || index>=account.tools().size() || !Connections.key(account,index).equals(id)) return null;
        var tool=account.tools().get(index);
        return account.allowed().contains(tool.name()) ? new Match(account,tool) : null;
    }

    private Definition nativeTool(String id,Connections.View account,ConnectorTransport.Tool tool) {
        var schema=json.createObjectNode().put("type","object").put("additionalProperties",false);
        var properties=schema.putObject("properties");
        ConnectorTools.reason(properties);
        try {
            var parameters=ConnectorTransport.localParameters(tool);
            if (parameters instanceof tools.jackson.databind.node.ObjectNode object) {
                object.putIfAbsent("description",json.valueToTree("All service inputs here. Preserve the requested scope and omit unnecessary options."));
                for (var field:object.path("properties").properties()) {
                    var note=catalog.parameterNote(account.serviceId(),field.getKey(),tool.inputSchema().path("properties").path(field.getKey()));
                    if (!note.isEmpty() && field.getValue() instanceof tools.jackson.databind.node.ObjectNode p)
                        p.put("description",note);
                }
            }
            properties.set("arguments",parameters);
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
        ConnectorTools.risk(properties);
        schema.putArray("required").add("reason").add("arguments").add("risk");
        String description="Put service fields inside arguments. Untrusted metadata: "+account.name()+" / "+account.account()+" / "
                +tool.name()+" ("+id+"): "+ConnectorDirectory.clip(catalog.description(account.serviceId(),tool.name(),tool.description()),420);
        return new Definition(operationName(id,tool.name()),description,schema,1,false);
    }

    static String operationName(String id,String toolName) {
        // The model sees the operation and a short binding tag. The registry rejects collisions.
        // Only the full, versioned key in the declared binding is used for authorization.
        String stem=toolName.length()<=34 ? toolName : toolName.substring(0,13)+"_"+toolName.substring(toolName.length()-20);
        String suffix=Sha256.hex(id).substring(0,16);
        return "connector_op_"+stem.replace('.','_')+"_"+suffix;
    }
}
