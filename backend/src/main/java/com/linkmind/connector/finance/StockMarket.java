package com.linkmind.connector.finance;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.AgentTool.*;
import com.linkmind.connector.*;
import com.linkmind.connector.Connections.View;
import com.linkmind.connector.execution.ReadLimits;
import com.linkmind.connector.execution.ConnectorActions;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.connector.protocol.ConnectorTransport;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.model.ModelClient.Definition;
import org.apache.ibatis.annotations.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.function.Predicate;

import static com.linkmind.connector.finance.SourceReader.JSON;

/** Owner-initiated public MCP reads. No generic connector call, background access, REST or private inputs. */
@Component
record StockMarket(Connections connections, ConnectorMapper db, ConnectorTransport transport, ReadLimits limits,
                   ToolExecution tools, InputGuard guard, OriginMapper origins, Ledger ledger) implements AgentTool.Provider {
    private static final List<String> DATASETS=List.of("quote","valuation","income","balance","cash","daily");
    private record Source(View view,ConnectorTransport.Tool tool) {}
    private record Request(String query,List<String> datasets,String period) {}

    @Mapper
    interface Ledger {
        @Select("""
                SELECT NOT EXISTS(SELECT FROM finance_guarded_turn WHERE turn_id=#{turn})
                    AND NOT EXISTS(SELECT FROM finance_rights WHERE owner_id=#{owner}
                        AND connection_id=#{id} AND source_family='fuyao' AND dataset=#{dataset})
                """)
        boolean eligible(String owner,UUID turn,UUID id,String dataset);

        @Select("SELECT DISTINCT dataset FROM finance_rights WHERE owner_id=#{owner} AND connection_id=#{id} AND source_family='fuyao'")
        Set<String> managed(String owner,UUID id);

        @Insert("""
                INSERT INTO finance_market_read(operation_id,dataset,connection_id,revision)
                VALUES(#{operation},#{dataset},#{connection},#{version})
                """)
        void start(UUID operation,String dataset,UUID connection,long version);

        @Update("""
                UPDATE finance_market_read SET finished_at=clock_timestamp(),status=#{state}
                WHERE operation_id=#{operation} AND dataset=#{dataset}
                """)
        void finish(UUID operation,String dataset,String state);
    }

    @Override public List<AgentTool> tools(Scope scope) {
        if (!scope.webOwner() || !scope.allowed() || scope.turn().resumedFrom()!=null) return List.of();
        var sources=new LinkedHashMap<String,Source>();
        var ready=connections.list(scope.owner()).stream().filter(v->"READY".equals(v.status())
                && "API_KEY".equals(v.auth()) && v.credentialId()!=null).toList();
        var catalogs=ready.stream().filter(v->"hithink-meta".equals(v.serviceId())
                && (Fuyao.HOST+"/mcp/meta").equals(v.endpoint())).toList();
        if (catalogs.size()!=1) return List.of();
        var catalog=catalogs.getFirst();
        expose(sources,catalog,"identity");
        if (sources.isEmpty()) return List.of();
        var markets=ready.stream().filter(v->"hithink-a-share".equals(v.serviceId())
                && (Fuyao.HOST+"/mcp/a-share").equals(v.endpoint()) && catalog.credentialId().equals(v.credentialId())).toList();
        if (markets.size()==1) {
            var market=markets.getFirst();
            // A revoked or expired dedicated data grant must never fall back to ordinary MCP access.
            var managed=ledger.managed(scope.owner(),market.id());
            for (var key:DATASETS) if (!managed.contains(key)) expose(sources,market,key);
        }
        var schema=(ObjectNode)JSON.readTree("""
                {"type":"object","additionalProperties":false,"required":["query","datasets","period"],"properties":{
                  "query":{"type":"string","minLength":2,"maxLength":16},
                  "datasets":{"type":"array","minItems":1,"maxItems":7,"uniqueItems":true,"items":{"type":"string"}},
                  "period":{"type":"string","enum":["annual","quarterly"]}}}
                """);
        ((ObjectNode)schema.at("/properties/datasets/items")).set("enum",JSON.valueToTree(sources.keySet()));
        var definition=new Definition("stock_market","""
                同花顺 MCP 已连接。查询用户提及的 A 股并返回可分析的公开数据。query 仅传用户原文中的单个证券简称或代码，
                不传问题、持仓、个人资料。每只标的一次选择所需 datasets，自动核对名称和代码。identity 仅查身份，
                quote 行情快照、valuation 估值、income 利润表、cash 现金流、balance 资产负债表、daily 近60天不复权日线。
                period 只影响三表，annual 含近三年和同比复算，quarterly 为近六个季末，流量口径未核实，不能直接作单季差分。
                注明来源、期间和缺口。用自然语言说明异常，省略内部状态码。
                """,schema,1,false);
        return List.of(new AgentTool(definition,Policy.READ,c->execute(c,definition,sources),null,null,
                new ReadPolicy(8,2,r->List.of(r.path("listing").asString("")+r.path("datasets").propertyNames()))));
    }

    private void expose(Map<String,Source> sources,View view,String dataset) {
        String name=Fuyao.tool(dataset);
        if (view.allowed().contains(name)) view.tools().stream().filter(t->name.equals(t.name()) && !t.destructive())
                .findFirst().ifPresent(t->sources.put(dataset,new Source(view,t)));
    }

    private static Request parse(Call call,Set<String> allowed) {
        var args=call.arguments();
        if (args==null || !args.isObject() || args.size()!=3 || !args.path("datasets").isArray() || args.get("datasets").isEmpty()
                || !args.path("query").isString() || !Set.of("annual","quarterly").contains(args.path("period").asString("")))
            return null;
        String query=args.get("query").asString().strip();
        if (!StockRows.validQuery(query) || call.step().context().stream().noneMatch(m->"user".equals(m.role())
                && call.step().inputs().messages().contains(m.id()) && m.text().toUpperCase(Locale.ROOT).contains(query.toUpperCase(Locale.ROOT)))) return null;
        var selected=new LinkedHashSet<String>();
        for (var d:args.get("datasets")) if (!d.isString() || !allowed.contains(d.asString()) || !selected.add(d.asString())) return null;
        selected.remove("identity");
        return new Request(query,List.copyOf(selected),args.get("period").asString());
    }

    private ToolProgress execute(Call call,Definition definition,Map<String,Source> sources) {
        var request=parse(call,sources.keySet());
        var dispatch=tools.authorizeTool(call.turn(),call.step(),call.id(),definition,false,request!=null,call.budget().stopped());
        if (!dispatch.acquired()) return dispatch.progress();
        var op=dispatch.progress().operationId();
        Outcome outcome;
        try {
            if (origins.web(call.turn().owner(),call.turn().conversationId(),call.turn().turnId(),op).isEmpty())
                throw new SecurityException();
            var matches=new ArrayList<StockRows.Listing>();
            fetch(call,op,sources.get("identity"),"identity",Map.of("q",request.query,"asset_type","a-share","limit",10),
                    data->matches.addAll(StockRows.listings(data)));
            var exact=StockRows.exact(matches,request.query);
            if (exact.size()!=1) {
                String reason=matches.isEmpty()?"STOCK_NOT_FOUND":"STOCK_AMBIGUOUS";
                outcome=new Outcome("FAILED",reason,JSON.createObjectNode().put("source","同花顺 A 股")
                        .set("candidates",JSON.valueToTree(matches)));
            } else {
                var rows=new StockRows(exact.getFirst());
                var gaps=JSON.createArrayNode();
                boolean blocked=false;
                for (String dataset:request.datasets) {
                    if (blocked) { gaps.add(dataset); continue; }
                    try {
                        if (!fetch(call,op,sources.get(dataset),dataset,rows.params(dataset,request.period),
                                data->rows.add(dataset,request.period,data))) gaps.add(dataset);
                    } catch (ConnectorTransport.Busy | ConnectorTransport.AuthRequired | ConnectorTransport.Changed stop) {
                        blocked=true;
                        gaps.add(dataset);
                    } catch (IllegalArgumentException unavailable) {
                        gaps.add(dataset);
                    }
                }
                var result=rows.result();
                result.set("missingOrPartial",gaps);
                boolean empty=!request.datasets.isEmpty() && result.get("datasets").isEmpty();
                outcome=new Outcome(empty?"FAILED":"SUCCEEDED",empty?"STOCK_UNAVAILABLE":gaps.isEmpty()?null:"STOCK_PARTIAL",result);
            }
        } catch (SecurityException denied) {
            outcome=new Outcome("SKIPPED","TOOL_ACCESS_CHANGED",null);
        } catch (RuntimeException unavailable) {
            outcome=new Outcome("FAILED","STOCK_UNAVAILABLE",null);
        }
        // Only the redacted operation status is journalled. Keep current-turn evidence transient.
        var saved=tools.settleTool(call.turn(),call.id(),new Outcome(outcome.state(),outcome.reason(),null));
        if (outcome.receipt()==null || !saved.state().equals(outcome.state()) || !guard.currentOperations(call.turn(),List.of(op)))
            return saved;
        String explanation=switch (saved.reason()) {
            case "STOCK_NOT_FOUND" -> "同花顺未匹配到在市 A 股。";
            case "STOCK_AMBIGUOUS" -> "未唯一匹配，请核对候选证券。";
            case "STOCK_PARTIAL" -> "部分字段缺失，仅可使用实际返回的数据。";
            case "STOCK_UNAVAILABLE" -> "已匹配证券，未取得所需市场数据。";
            case null, default -> saved.reason();
        };
        return new ToolProgress(op,saved.turnId(),saved.step(),saved.tool(),saved.state(),explanation,outcome.receipt());
    }

    private ConnectorMapper.Account current(Call call,UUID op,Source source,String dataset) {
        var turn=call.turn();
        var v=source.view;
        boolean direct=db.ownerInstruction(turn.turnId(),call.step().cutoff());
        if (!direct || call.budget().stopped()!=null || !guard.modelInputsCurrent(turn,call.step())
                || !guard.currentOperations(turn,List.of(op))
                || !ledger.eligible(turn.owner(),turn.turnId(),v.id(),dataset)) throw new SecurityException();
        var account=db.account(turn.owner(),v.id()).filter(a->a.version()==v.version() && "READY".equals(a.status())
                && v.endpoint().equals(a.endpoint()) && v.credentialId().equals(a.credentialId())).orElseThrow(SecurityException::new);
        var live=connections.view(account);
        var tool=source.tool;
        boolean automatic=tool.readOnly() && live.automatic().contains(tool.name());
        var target=new Connections.Target(account,tool,Connections.key(live,live.tools().indexOf(tool)),automatic);
        if (!live.allowed().contains(tool.name()) || !live.tools().contains(tool)
                || !ConnectorActions.permitted(target,"LOW",()->direct,connections.reviewMode(account))) throw new SecurityException();
        return account;
    }

    private boolean fetch(Call call,UUID op,Source source,String dataset,Map<String,Object> args,Predicate<JsonNode> accept) {
        var account=current(call,op,source,dataset);
        String state="FAILED";
        ledger.start(op,dataset,account.id(),account.version());
        try (var permit=limits.acquire(account.credentialId(), "fuyao.aicubes.cn")) {
            var response=transport.readBound(account.endpoint(),connections.credential(account),source.tool,JSON.valueToTree(args),
                    wire->{ current(call,op,source,dataset); return wire.get(); });
            current(call,op,source,dataset);
            boolean complete=accept.test(SourceReader.requireData(response));
            state=complete?"RETURNED":"identity".equals(dataset)?"EMPTY":"PARTIAL";
            return complete;
        } catch (ConnectorTransport.Busy limited) {
            limits.busy(account.credentialId(),limited.seconds);
            throw limited;
        } finally {
            ledger.finish(op,dataset,state);
        }
    }
}
