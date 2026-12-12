package com.linkmind.conversation.connector;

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

import java.util.function.Supplier;

/** Two short transactions around the remote read. The second checks the original snapshot again. */
@Component
public record ConnectorRuntime(TurnJournal journal, InputGuard guard, ConversationMapper calls, WorkAccess workItems,
                               ConnectorActions actions, ConnectorDirectory directory,TransactionTemplate tx) {
    public ToolProgress run(Turn work,Step step,Proposal call,JsonNode args,Supplier<String> stop) {
        String name=call.name();
        boolean discovery=ConnectorTools.discovery(name);
        var start=tx.execute(s->{
            guard.lockToolScope(work);
            var row=calls.findTool(work.turnId(),call.id()).orElseThrow();
            String denial=guard.toolDenial(work,step,row,stop.get(),!discovery);
            if (!row.tool().equals(name) || !row.argumentHash().equals(call.fingerprint())) denial="TOOL_CALL_CONFLICT";
            var entry=workItems.entry(work.conversationId());
            var def=ConnectorTools.forEntry(entry).stream().filter(d->d.name().equals(name)).findFirst();
            if (def.isEmpty() || !step.definitions().contains(def.get())) denial="TOOL_NOT_DECLARED";
            if (!"PROPOSED".equals(row.state())) {
                if ("DISPATCHED".equals(row.state())) return TurnJournal.redacted(row,"TOOL_ALREADY_DISPATCHED");
                return denial==null?journal.progress(row):TurnJournal.redacted(row,denial);
            }
            if (denial!=null) return journal.settle(row,new Outcome("SKIPPED",denial,null));
            if (!valid(def.get().parameters().path("properties"),args))
                return journal.settle(row,new Outcome("SKIPPED","TOOL_ARGUMENTS",null));
            calls.dispatchTool(row.operationId());
            return journal.progress(calls.findTool(work.turnId(),call.id()).orElseThrow());
        });
        if (!"DISPATCHED".equals(start.state())) return start;
        Outcome outcome;
        try {
            JsonNode receipt=switch(name) {
                case "connector_search" -> directory.search(work.owner(),args.path("query").asString(),args.path("offset").asInt());
                case "connector_describe" -> actions.describe(work,start.operationId(),args.path("id").asString());
                default -> actions.propose(work,step.cutoff(),start.operationId(),name,args,
                        "WORKER".equals(workItems.entry(work.conversationId())),()->stop.get()==null && calls.isRunning(work.turnId()));
            };
            outcome=new Outcome("SUCCEEDED",null,receipt);
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException bad) {
            outcome=new Outcome("SKIPPED","CHECK_CONNECTOR_SCOPE_SCHEMA_AND_ARGUMENTS",null);
        } catch (IllegalStateException unavailable) {
            outcome=new Outcome("FAILED","CONNECTOR_UNAVAILABLE",null);
        }
        var settled=outcome;
        return tx.execute(s->{
            guard.lockToolScope(work);
            var row=calls.findTool(work.turnId(),call.id()).orElseThrow();
            String denial=guard.toolDenial(work,step,row,stop.get(),false);
            if (!guard.currentOperations(work,java.util.List.of(start.operationId()))) denial="TOOL_ACCESS_CHANGED";
            return journal.settle(row,denial==null?settled:new Outcome("SKIPPED",denial,null));
        });
    }

    private boolean valid(JsonNode properties,JsonNode args) {
        if (!args.isObject() || args.size()!=properties.size()) return false;
        for (var key:properties.propertyNames()) {
            var v=args.path(key);
            if ("integer".equals(properties.path(key).path("type").asString())) {
                if (!v.isIntegralNumber() || !v.canConvertToInt()) return false;
            } else if (!v.isString()) return false;
        }
        return true;
    }
}
