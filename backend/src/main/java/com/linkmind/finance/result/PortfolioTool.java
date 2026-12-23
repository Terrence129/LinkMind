package com.linkmind.finance.result;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.AgentTool.*;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.result.ResultProvider.ReaderContext;
import com.linkmind.conversation.result.ResultProvider.ResultRef;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.finance.input.PrivateInputs;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** Sole, owner-only proposal. Even DIRECT uses write preflight. V commits at the corrected reply boundary. */
@Component
record PortfolioTool(ToolExecution tools,PrivateInputs inputs,PortfolioResults portfolio,ResultBindings bindings,
                     OriginMapper origins,ObjectMapper json) implements AgentTool.Provider {
    private static final String NAME="portfolio_scenario";
    private static final Set<String> REASONS=Set.of("PORTFOLIO_INPUT_REQUIRED","PORTFOLIO_SELECTION_REQUIRED",
            "PORTFOLIO_REFRESH_UNAVAILABLE","SCENARIO_POLICY_REQUIRED","PORTFOLIO_VERSION_CHANGED");

    @Bean static TurnJournal.ProtectedTool protectPortfolio() {
        return new TurnJournal.ProtectedTool(NAME,REASONS);
    }

    public List<AgentTool> tools(Scope scope) {
        if (!scope.allowed() || !scope.webOwner()) return List.of();
        var definition=new Definition(NAME,"""
                Show confirmed local holdings with amounts hidden, simulate relative changes, end a scenario,
                hide amounts or refresh authorized quotes. Use alone. No trading. Never include holdings, amounts,
                identifiers or account details. Target a market MIC for price or quantity, foreign currency for fx,
                currency for cash. 10% = "0.10". Applying replaces named shocks on the base. Use only for an
                explicit exclusive change, compound only for a further relative change. During a scenario, ask
                whether refresh should keep the prior base, end or reapply unless specified. A new portfolio
                requires show. Never infer a permission to reveal, save, send or trade.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"required":["kind"],"properties":{
                 "kind":{"enum":["show","apply","end","hide","refresh"],"type":"string"},
                 "scenarioPolicy":{"type":"string","enum":["keep","end","reapply"]},
                 "mode":{"type":"string","enum":["replace","only","compound"]},
                 "changes":{"type":"array","minItems":1,"maxItems":32,"items":{
                  "type":"object","additionalProperties":false,"required":["targetRef","factor","change","value","unit"],
                  "properties":{"targetRef":{"type":"string","maxLength":4},
                    "factor":{"type":"string","enum":["price","fx","quantity","cash"]},
                    "change":{"type":"string","enum":["relative"]},"value":{"type":"string","maxLength":9},
                    "unit":{"type":"string","enum":["ratio"]}}}}}}
                """),1,false);
        return List.of(new AgentTool(definition,Policy.DIRECT,call->execute(call,scope,definition)));
    }

    private Turn.ToolProgress execute(Call call,Scope scope,Definition definition) {
        var dispatch=tools.authorizeTool(call.turn(),call.step(),call.id(),definition,true,
                call.arguments()!=null && call.arguments().isObject(),call.budget().stopped());
        if (!dispatch.acquired()) return dispatch.progress();
        Outcome outcome;
        try {
            stage(scope,dispatch.progress().operationId(),call.arguments());
            outcome=new Outcome("SUCCEEDED",null,null);
        } catch (IllegalArgumentException | ResponseStatusException invalid) {
            String reason=invalid.getMessage();
            outcome=new Outcome("SKIPPED",reason!=null && REASONS.contains(reason)?reason:"TOOL_ARGUMENTS",null);
        }
        return tools.settleTool(call.turn(),call.id(),outcome);
    }

    void stage(Scope scope,UUID operation,JsonNode args) {
        if (!scope.allowed() || !scope.webOwner()) throw new IllegalArgumentException();
        var turn=scope.turn();
        var owner=scope.owner();
        var conversation=scope.conversationId();
        var origin=origins.web(owner,conversation,turn.turnId(),operation).orElseThrow(IllegalArgumentException::new);
        String kind=args.path("kind").asString("");
        var materials=inputs.bound(scope);
        if (kind.equals("show")) {
            if (args.size()!=1 || materials.isEmpty()) throw new IllegalArgumentException("PORTFOLIO_INPUT_REQUIRED");
            var ref=new ResultRef(owner,conversation,UUID.randomUUID(),1,UUID.randomUUID());
            bindings.stage(owner,conversation,turn.turnId(),operation,portfolio.name(),ref.resultId(),ref.privacyRef(),
                    null,portfolio.opening(ref,materials));
            return;
        }
        if (!Set.of("apply","end","hide","refresh").contains(kind)) throw new IllegalArgumentException();
        if ((!materials.isEmpty() && !kind.equals("refresh")) || materials.stream().anyMatch(m->m.portfolio()!=null))
            throw new IllegalArgumentException("PORTFOLIO_VERSION_CHANGED");
        var selected=bindings.selection(owner,conversation,origin.messageId());
        var candidates=bindings.active(owner,conversation).stream()
                .filter(link->selected.isEmpty() || selected.get().resultId().equals(link.resultId())
                        && selected.get().rev()==link.rev())
                .map(link->portfolio.resolve(owner,conversation,link)).flatMap(Optional::stream).toList();
        if (candidates.size()!=1) throw new IllegalArgumentException("PORTFOLIO_SELECTION_REQUIRED");
        var ref=candidates.getFirst();
        portfolio.checkOrigin(ref,origin.messageId());
        var reader=new ReaderContext(kind,null,null,false);
        var access=portfolio.access(ref,reader).orElseThrow(IllegalArgumentException::new);
        Map<String,String> values=Map.of();
        if (kind.equals("apply")) {
            if (!Set.of("kind","mode","changes").containsAll(args.propertyNames())) throw new IllegalArgumentException();
            values=portfolio.changes(ref,changes(args.path("changes")),args.has("mode")?args.path("mode").asString(""):"replace");
        } else if (kind.equals("refresh")) {
            if (!Set.of("kind","scenarioPolicy").containsAll(args.propertyNames())) throw new IllegalArgumentException();
            if ("scenario".equals(access.status())) {
                if (!args.path("scenarioPolicy").isString()) throw new IllegalArgumentException("SCENARIO_POLICY_REQUIRED");
                values=Map.of("scenarioPolicy",args.path("scenarioPolicy").asString());
            } else if (args.has("scenarioPolicy")) throw new IllegalArgumentException();
        } else if (args.size()!=1) throw new IllegalArgumentException();
        var command=new Command(operation,ref.rev(),access.baseRef(),access.privacyEpoch(),kind,values);
        if (kind.equals("refresh")) {
            try {
                if (!materials.isEmpty()) portfolio.imported(ref,command,materials);
                else portfolio.refresh(ref,command,reader);
            } catch (ResponseStatusException unavailable) {
                throw new IllegalArgumentException("PORTFOLIO_VERSION_CHANGED".equals(unavailable.getReason())
                        ?"PORTFOLIO_VERSION_CHANGED":"PORTFOLIO_REFRESH_UNAVAILABLE");
            }
        }
        bindings.stage(owner,conversation,turn.turnId(),operation,portfolio.name(),ref.resultId(),ref.privacyRef(),command);
    }

    static Map<String,String> changes(JsonNode changes) {
        if (!changes.isArray() || changes.isEmpty() || changes.size()>32) throw new IllegalArgumentException();
        var result=new LinkedHashMap<String,String>();
        for (var item:changes) {
            if (!item.isObject() || !item.propertyNames().equals(Set.of("targetRef","factor","change","value","unit"))
                    || !"relative".equals(item.path("change").asString("")) || !"ratio".equals(item.path("unit").asString(""))
                    || !item.path("value").isString() || !item.path("targetRef").isString()
                    || !Set.of("price","quantity","cash","fx").contains(item.path("factor").asString("")))
                throw new IllegalArgumentException();
            String id=item.path("factor").asString()+"_"+item.path("targetRef").asString();
            if (result.put(id,item.path("value").asString())!=null) throw new IllegalArgumentException();
        }
        return Map.copyOf(result);
    }
}
