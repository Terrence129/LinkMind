package com.linkmind.connector.finance;

import com.linkmind.connector.*;
import com.linkmind.connector.protocol.*;
import com.linkmind.finance.data.source.*;
import tools.jackson.databind.JsonNode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

final class Fuyao {
    static final String HOST="https://fuyao.aicubes.cn";
    static final Map<String,String> PATHS=Map.of(
            "quote","prices/snapshot","daily","prices/historical-batch",
            "income","financials/income-statements-batch","balance","financials/balance-sheets-batch",
            "cash","financials/cash-flow-statements-batch");

    static String tool(String dataset) {
        if ("identity".equals(dataset)) return "get_meta_tickers_search";
        if ("valuation".equals(dataset)) return "get_a_share_valuations_snapshot";
        return "get_a_share_"+PATHS.get(dataset).replace("-batch","").replace('/','_').replace('-','_');
    }
    static Map<String,Object> args(Query q,String dataset,List<String> symbols) {
        if (!PATHS.containsKey(dataset) || symbols.isEmpty() || symbols.size()>10
                || symbols.stream().anyMatch(s -> !s.matches("[0-9]{6}[.](SH|SZ|BJ)")))
            throw new SourceDispatch.Rejected("unsupported_symbols");
        var params=new LinkedHashMap<String,Object>();
        params.put("thscodes",String.join(",",symbols));
        if ("quote".equals(dataset)) return params;
        var period=q.period();
        if (period.from().plusYears(10).isBefore(period.end())) throw new SourceDispatch.Rejected("period_limit");
        params.put("start",period.from().atStartOfDay(MarketRows.SH).toInstant().toEpochMilli());
        params.put("end",period.end().atStartOfDay(MarketRows.SH).toInstant().toEpochMilli());
        if ("daily".equals(dataset)) {
            params.put("interval","1d");
            params.put("adjust",q.adjustment().method().name().toLowerCase(Locale.ROOT));
        } else params.put("period","quarterly");
        return params;
    }
    static Map<String,Object> mcpArgs(Map<String,Object> params,String dataset) {
        if ("quote".equals(dataset)) return params;
        var single=new LinkedHashMap<>(params);
        var code=(String)single.remove("thscodes");
        if (code.contains(",")) throw new SourceDispatch.Rejected("unsupported_symbols");
        single.put("thscode",code);
        return single;
    }

    private static String query(Map<String,Object> params) {
        return params.entrySet().stream().map(e -> e.getKey()+"="+URLEncoder.encode(e.getValue().toString(),StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    static JsonNode data(ConnectorHttp http, ConnectorTransport transport, Connections connections,
                         ConnectorMapper.Account account, Access access, SourceDispatch gate, Query q, List<String> symbols) {
        if (!"CN".equals(access.market()) || !(HOST+"/mcp/a-share").equals(account.endpoint())
                || !"API_KEY".equals(account.auth())) throw new SourceDispatch.Rejected("unsupported_source");
        String dataset=access.dataset();
        var params=args(q,dataset,symbols);
        var view=connections.view(account);
        var name=tool(dataset);
        var current=view.tools().stream().filter(t -> name.equals(t.name()) && !t.destructive()
                && view.allowed().contains(name)).findFirst();
        if (current.isEmpty()) throw new SourceDispatch.Rejected("tool_not_authorized");
        if ("ASK".equals(connections.reviewMode(account))) throw new SourceDispatch.Rejected("review_required");
        var credential=connections.credential(account);
        if (access.protocol()==Access.Protocol.MCP)
            return transport.readBound(account.endpoint(),credential,current.get(),SourceReader.JSON.valueToTree(mcpArgs(params,dataset)),gate);
        if (access.protocol()!=Access.Protocol.REST) throw new SourceDispatch.Rejected("protocol_denied");
        return rest(http,credential,gate,"/api/a-share/"+PATHS.get(dataset),params);
    }

    private static JsonNode rest(ConnectorHttp http,Credential credential,SourceDispatch gate,String path,Map<String,Object> params) {
        String response=gate.exchange(()->http.sendLimited("GET",HOST+path+"?"+query(params),
                Map.of("X-api-key",credential.value(),"Accept","application/json"),null,gate.bytes(),gate.millis())).body();
        return SourceReader.JSON.readTree(response);
    }

    /** News identifies a possible disclosure only. A cursor is never a floating-point timestamp. */
    static List<String> announcements(ConnectorHttp http, Credential credential, SourceDispatch gate, String symbol) {
        if (!symbol.matches("[0-9]{6}[.](SH|SZ|BJ)") || !credential.apiKey()
                || !(HOST+"/mcp/a-share").equals(credential.endpoint())) throw new SourceDispatch.Rejected("invalid_symbol");
        return noticeIds(cursor->SourceReader.requireData(rest(http,credential,gate,"/api/news/notice/list",
                Map.of("thscode",symbol,"ctime",cursor,"limit",50,"classify","all"))));
    }

    static List<String> noticeIds(Function<String,JsonNode> page) {
        String cursor="0";
        var seen=new HashSet<String>();
        var ids=new LinkedHashSet<String>();
        while (seen.size()<32) {
            if (!seen.add(cursor)) throw new SourceDispatch.Rejected("repeated_cursor");
            var data=page.apply(cursor);
            var rows=data.path("items");
            if (!rows.isArray()) throw new SourceDispatch.Rejected("invalid_page");
            if (rows.isEmpty()) return List.copyOf(ids);
            for (var row:rows) {
                String seq=row.path("seq").asString("");
                if (!seq.matches("[0-9]{1,32}")) throw new SourceDispatch.Rejected("invalid_sequence");
                ids.add(seq);
            }
            if (!data.path("next_ctime").isString()) throw new SourceDispatch.Rejected("missing_cursor");
            cursor=data.get("next_ctime").asString();
            if (cursor.isBlank() || cursor.length()>128) throw new SourceDispatch.Rejected("invalid_cursor");
        }
        throw new SourceDispatch.Rejected("page_limit");
    }
}
