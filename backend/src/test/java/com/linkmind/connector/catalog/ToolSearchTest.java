package com.linkmind.connector.catalog;

import com.linkmind.connector.Connections.View;
import com.linkmind.connector.protocol.ConnectorTransport.Tool;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ToolSearchTest {
    private final ObjectMapper json=new ObjectMapper();

    private View account(String label,List<Tool> tools) {
        var allowed=tools.stream().map(Tool::name).filter(n->!n.equals("private")).toList();
        return new View(UUID.randomUUID(),"服务",label,"https://example.org/mcp","NONE","MCP","READY",1,
                tools,allowed,allowed,null,null,null,"MCP/test");
    }

    // Hermes TestRelevanceFloor, adapted to versioned LinkMind grants.
    @Test void rejectIncidentalMatchesButRetainShortAndExactQueries() {
        var schema=json.createObjectNode().put("type","object");
        var a=account("test",List.of(
                new Tool("github_rerun_failed_workflow_run_jobs","Re-run failed jobs in a workflow run",schema,true),
                new Tool("github_create_issue","Open a new issue in a GitHub repository",schema,true),
                new Tool("github_list_issues","List issues in a repository",schema,true),
                new Tool("slack_send_message","Post a message into a Slack channel",schema,true),
                new Tool("gist_save_snippet","Save a shell command snippet as a gist",schema,true),
                new Tool("codeql_scan","Scan code for vulnerabilities and execute analysis",schema,true)));
        var source=Map.of(a,ToolSearch.index(a));
        var partial=ToolSearch.rank("run shell command execute code",source);
        assertFalse(partial.isEmpty());
        assertTrue(partial.stream().noneMatch(ToolSearch.Hit::nominate));
        assertEquals(2,ToolSearch.rank("list issues",source).getFirst().index());
        assertEquals(3,ToolSearch.rank("send message",source).getFirst().index());
        var hits=ToolSearch.rank("create issue github repository title",source).stream()
                .filter(ToolSearch.Hit::nominate).toList();
        assertEquals(1,hits.size());
        assertEquals(1,hits.getFirst().index());
        assertEquals(1,ToolSearch.rank("github_create_issue",source).getFirst().index());
        assertTrue(ToolSearch.rank("github_create_issue",source).getFirst().nominate());
    }

    @Test void accountAndParameterExamplesCannotNominateATool() {
        var schema=json.createObjectNode().put("type","object");
        schema.putObject("properties").putObject("item").put("description","example: workspace");
        var view=account("archive",List.of(new Tool("list","List items",schema,true),
                new Tool("open_workspace","Open workspace",schema,true)));
        var source=Map.of(view,ToolSearch.index(view));
        var hits=ToolSearch.rank("workspace",source);
        assertEquals(1,hits.getFirst().index());
        assertTrue(hits.getFirst().nominate());
        assertFalse(hits.getLast().nominate());
        assertTrue(ToolSearch.rank("archive",source).stream().noneMatch(ToolSearch.Hit::nominate));
    }

    @Test void partialCharacterOverlapBreaksTiesButCannotRetrieveByItself() {
        var schema=json.createObjectNode().put("type","object");
        var view=account("workspace",List.of(new Tool("a","展品仓库",schema,true),
                new Tool("b","展品名称",schema,true)));
        var source=Map.of(view,ToolSearch.index(view));
        assertEquals(1,ToolSearch.rank("展品全称",source).getFirst().index());
        assertTrue(ToolSearch.rank("全称",source).isEmpty());
    }

    @Test void contextRefinesExistingHitsWithoutNominatingToolsOrCreatingMatches() {
        var schema=json.createObjectNode().put("type","object");
        var tools=List.of(new Tool("courier","包裹配送公司",schema,true),
                new Tool("location","包裹最后中转站",schema,true));
        var first=account("西区",tools);
        var second=account("东区",tools);
        var sources=Map.of(first,ToolSearch.index(first),second,ToolSearch.index(second));
        var hits=ToolSearch.rank("包裹",sources,"东区的包裹最后到哪个中转站");
        assertEquals(4,hits.size());
        assertEquals(1,hits.getFirst().index());
        assertEquals(second,hits.getFirst().view());
        assertTrue(ToolSearch.rank("missing",sources,"包裹最后中转站").isEmpty());
        assertTrue(ToolSearch.rank("西区",sources,"包裹配送公司").stream().noneMatch(ToolSearch.Hit::nominate));
        assertEquals(0,ToolSearch.rank("courier",sources,"中转站").getFirst().index());
    }

    @Test void recoverRareFieldWithinNamedAccountWithoutGrantingExecution() {
        var schema=json.createObjectNode().put("type","object");
        var tools=new ArrayList<Tool>();
        for (int i=0;i<8;i++) tools.add(new Tool("log_"+i,"借阅记录"+i,schema,true));
        tools.add(new Tool("fee","预估费用元",schema,true));
        var a=account("南馆",tools);
        var b=account("北馆",tools);
        var sources=Map.of(a,ToolSearch.index(a),b,ToolSearch.index(b));
        var hits=ToolSearch.rank("借阅 预算",sources,"南馆借阅的预算多少元");
        assertTrue(hits.stream().limit(5).anyMatch(h->h.view()==a && h.index()==8 && !h.nominate()));
        assertTrue(ConnectorDirectory.ambiguous(sources.keySet(),a,"fee"));
        assertTrue(ToolSearch.rank("missing",sources,"南馆借阅的预算多少元").isEmpty());
    }

    @Test void datesCannotPromoteUnrelatedNumberedTools() {
        var schema=json.createObjectNode().put("type","object");
        var view=account("private",List.of(new Tool("report_2026","订单",schema,true),
                new Tool("stock_history","quarterly holdings",schema,true)));
        var source=Map.of(view,ToolSearch.index(view));
        var hits=ToolSearch.rank("holdings 2026-09-30",source);
        assertEquals(1,hits.size());
        assertEquals(1,hits.getFirst().index());
        assertEquals(0,ToolSearch.rank("report_2026",source).getFirst().index());
    }

    @Test void preciseAcrossLanguagesAccountsAndSizes() {
        var schema=json.createObjectNode().put("type","object");
        var expected=Map.of("南区文件历史版本记录","file_versions","南区基金历史季度股票持仓","fund_stocks",
                "南区基金最新净值快照","fund_nav","南区会议参与人员名单","meeting_guests",
                "南区股票行情价格快照","stock_quote","南区工单变更历史","ticket_history");
        var fixtures=new ArrayList<Tool>();
        expected.forEach((q,n)->fixtures.add(new Tool(n,q.substring(2),schema,true)));
        fixtures.add(new Tool("private","内部禁止披露",schema,true));
        for (int count:new int[]{100,1500,10000}) {
            var sources=new LinkedHashMap<View,List<ToolSearch.Entry>>();
            for (var label:List.of("北区","南区")) {
                var a=account(label,fixtures);
                sources.put(a,ToolSearch.index(a));
            }
            String[] distractors={"版本发布记录","基金历史债券持仓","最新场内行情快照","会议参与时长","变更历史汇总"};
            for (int i=expected.size()*2;i<count;) {
                var others=new ArrayList<Tool>();
                for (int end=Math.min(count,i+200);i<end;i++)
                    others.add(new Tool("list_"+i,distractors[i%distractors.length],schema,true));
                var a=account("分部"+i,others);
                sources.put(a,ToolSearch.index(a));
            }
            for (var example:expected.entrySet()) {
                var best=ToolSearch.rank(example.getKey(),sources).getFirst();
                assertEquals("南区",best.view().account());
                assertEquals(example.getValue(),best.view().tools().get(best.index()).name());
            }
            assertTrue(ToolSearch.rank("内部禁止披露",sources).isEmpty());
            assertEquals(2,ToolSearch.rank("file_versions",sources).size());
        }
    }
}
