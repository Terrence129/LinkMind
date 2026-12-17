package com.linkmind.conversation.connector;

import com.linkmind.channel.archive.HistoryWork;
import com.linkmind.agent.tool.AgentTool.Call;
import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.connector.catalog.ConnectorDirectory;
import com.linkmind.connector.execution.ConnectorActions;
import com.linkmind.connector.execution.ConnectorTools;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.conversation.turn.Turn.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.*;
import java.util.concurrent.Executor;
import com.linkmind.agent.tool.AgentTool.Group;
import java.util.function.Supplier;

/** The dispatcher supplies a single operation or an admitted segment of independent reads. */
@Component
public record ConnectorRuntime(TurnJournal journal, InputGuard guard, ConversationMapper calls, WorkAccess workItems,
                               ConnectorActions actions, ConnectorDirectory directory,TransactionTemplate tx,
                               HistoryWork history) {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(ConnectorRuntime.class);
    private record Pending(Call input, ToolProgress progress, String binding) {}

    public List<ToolProgress> batch(List<Call> inputs, Map<String,String> bindings, Executor workers) {
        var first=inputs.getFirst();
        var work=first.turn();
        var step=first.step();
        Supplier<String> stop=first.budget()::stopped;
        long begin=System.nanoTime();
        var admitted=tx.execute(s->{
            guard.lockToolScope(work);
            // toolDenial checks the live scope for each call. Only share material checks within this lock.
            boolean current=guard.materialsCurrent(work,step);
            return inputs.stream().map(input->admit(input,bindings.get(input.proposal().name()),current)).toList();
        });
        long ready=System.nanoTime();
        var results=Group.ordered(admitted,workers,item->execute(item,stop));
        long received=System.nanoTime();
        var progress=tx.execute(s->{
            guard.lockToolScope(work);
            boolean current=guard.materialsCurrent(work,step);
            var stale=guard.staleOperations(work,admitted.stream()
                    .map(p->p.progress().operationId()).toList());
            var ordered=new ArrayList<ToolProgress>();
            for (int i=0;i<admitted.size();i++) {
                var item=admitted.get(i);
                var row=calls.findTool(work.turnId(),item.input().id()).orElseThrow();
                String denial=guard.toolDenial(work,step,row,stop.get(),false,()->current);
                if (stale.contains(row.operationId())) denial="TOOL_ACCESS_CHANGED";
                if (results.get(i)==null) {
                    ordered.add(denial==null?item.progress():TurnJournal.redacted(row,denial));
                } else {
                    ordered.add(journal.settle(row,denial==null?results.get(i):new Outcome("SKIPPED",denial,null)));
                }
            }
            return List.copyOf(ordered);
        });
        LOG.debug("connector turn={} step={} size={} admitMs={} executeMs={} settleMs={}",work.turnId(),step.number(),
                inputs.size(),(ready-begin)/1000000,(received-ready)/1000000,(System.nanoTime()-received)/1000000);
        return progress;
    }

    private Pending admit(Call input,String binding,boolean current) {
        var work=input.turn();
        var call=input.proposal();
        String name=call.name();
        var row=calls.findTool(work.turnId(),call.id()).orElseThrow();
        String denial=guard.toolDenial(work,input.step(),row,input.budget().stopped(),!ConnectorTools.discovery(name),()->current);
        if (denial==null && "WORKER".equals(input.step().audience().scope().entry()) && !ConnectorTools.discovery(name)) {
            var reading=history.progress(work.conversationId());
            if (reading.isPresent() && (!reading.get().finished() || name.equals("connector_watch")))
                denial="CHECK_READING_SCOPE_AND_PROGRESS";
        }
        if (!row.tool().equals(name) || !row.argumentHash().equals(call.fingerprint())) denial="TOOL_CALL_CONFLICT";
        var def=input.step().declared(name);
        if (def.isEmpty() || !ConnectorTools.handles(name)) denial="TOOL_NOT_DECLARED";
        if (!"PROPOSED".equals(row.state())) {
            if ("DISPATCHED".equals(row.state())) denial="TOOL_ALREADY_DISPATCHED";
            return new Pending(input,denial==null?journal.progress(row):TurnJournal.redacted(row,denial),binding);
        }
        if (denial==null) {
            var args=input.arguments();
            boolean valid=binding==null ? valid(def.get().definition().parameters().path("properties"),args)
                    : args.isObject() && args.size()==(args.has("risk")?3:2) && args.path("arguments").isObject() && args.path("reason").isString();
            if (args.has("risk") && !Set.of("LOW","REVIEW").contains(args.path("risk").asString(""))) valid=false;
            if (!valid) denial="TOOL_ARGUMENTS";
        }
        if (denial!=null) return new Pending(input,journal.settle(row,new Outcome("SKIPPED",denial,null)),binding);
        return new Pending(input,journal.progress(calls.dispatchTool(row.operationId()).orElseThrow()),binding);
    }

    // Only the current, already-admitted user message may inform local scope checks. Never send it to a registry.
    private static String requestText(Call input) {
        var step=input.step();
        for (var message:step.context().reversed()) {
            if ("user".equals(message.role()) && input.turn().turnId().equals(message.turnId())
                    && step.inputs().messages().contains(message.id())) return message.text();
        }
        return "";
    }

    private Outcome execute(Pending item,Supplier<String> stop) {
        if (!"DISPATCHED".equals(item.progress().state())) return null;
        var input=item.input();
        var work=input.turn();
        var op=item.progress().operationId();
        var args=input.arguments();
        String name=input.proposal().name();
        try {
            if (item.binding()!=null) {
                name="connector_call";
                args=JsonNodeFactory.instance.objectNode().put("id",item.binding())
                        .put("risk",args.path("risk").asString("")).put("arguments",args.path("arguments").toString()).put("reason",args.path("reason").asString());
            }
            JsonNode receipt=switch(name) {
                case "connector_search" -> directory.search(work.owner(),args.path("query").asString(),args.path("offset").asInt(),
                        args.path("account").asString(""),requestText(input));
                case "connector_decide" -> actions.reply(work,op,args,
                        ()->stop.get()==null && guard.callInputsCurrent(work,input.step()));
                case "connector_describe" -> actions.describe(work,op,args.path("id").asString());
                default -> actions.propose(work,input.step().cutoff(),op,name,args,requestText(input),
                        "WORKER".equals(workItems.entry(work.conversationId())),()->stop.get()==null && calls.isRunning(work.turnId()));
            };
            return new Outcome("SUCCEEDED",null,receipt);
        } catch (com.linkmind.connector.protocol.ConnectorTransport.InvalidArguments invalid) {
            return new Outcome("SKIPPED","TOOL_ARGUMENTS",invalid.issues()==null?null:
                    JsonNodeFactory.instance.objectNode().set("schemaErrors",invalid.issues()));
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException bad) {
            return new Outcome("SKIPPED","CHECK_CONNECTOR_SCOPE_SCHEMA_AND_ARGUMENTS",null);
        } catch (IllegalStateException unavailable) {
            return new Outcome("FAILED","CONNECTOR_UNAVAILABLE",null);
        } catch (RuntimeException failure) {
            LOG.warn("connector operation={} error={}",op,failure.getClass().getSimpleName());
            return new Outcome("UNKNOWN","TOOL_RECEIPT_MISSING",null);
        }
    }

    private boolean valid(JsonNode properties,JsonNode args) {
        if (!args.isObject() || args.size()>properties.size()) return false;
        for (var key:args.propertyNames()) if (!properties.has(key)) return false;
        for (var key:properties.propertyNames()) {
            if ("fresh".equals(key)) {
                if (args.has(key) && !args.path(key).isBoolean()) return false;
                continue;
            }
            if (("risk".equals(key) || "account".equals(key)) && !args.has(key)) continue;
            var v=args.path(key);
            if ("integer".equals(properties.path(key).path("type").asString())) {
                if (!v.isIntegralNumber() || !v.canConvertToInt()) return false;
            } else if (!v.isString()) return false;
        }
        return true;
    }
}
