package com.linkmind.conversation.result;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ResultValuesTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Projection example = json.readValue(getClass().getResourceAsStream("projection.json"),Projection.class);
    private final ResultLink link = example.link();
    private final ResultProvider.Access grant = new ResultProvider.Access(example.baseRef(),link.status(),
            link.privacyEpoch(),link.rightsEpoch(),link.expiresAt(),true);

    private Projection check(JsonNode plan, List<Projection.Control> controls, Map<String,Projection.Dataset> datasets) {
        return ResultValues.validate(new Projection(1,link,example.baseRef(),example.asOf(),example.freshness(),true,
                example.sourceLabels(),example.summaryMarkdown(),"untrusted-copy",datasets,controls,example.evidence(),plan),
                link,grant,json);
    }

    @Test void oversizedOrReboundPlanLeavesOriginalFallbackAndControls() {
        for (var bad : List.of(json.createObjectNode().put("unexpected","x".repeat(300000)),
                json.createObjectNode().put("version",2))) {
            var safe = check(bad,example.controls(),example.datasets());
            assertNull(safe.plan());
            assertNull(safe.copyText());
            assertEquals(example.summaryMarkdown(),safe.summaryMarkdown());
            assertEquals(example.datasets(),safe.datasets());
            assertEquals(example.controls(),safe.controls());
            assertFalse(ResultValues.render(safe,false).contains("untrusted-copy"));
        }
    }

    @Test void disabledControlsAndHiddenCellsDoNotBypassDomainChecks() {
        var controls = List.of(
                new Projection.Control("shock","number","变化","ratio","1.123456","0","2","0.01",null,false,null),
                new Projection.Control("shock","range","变化","ratio","0.1","0","2","0.01",List.of("unsafe"),false,null),
                new Projection.Control("shock","number","变化","CNY",null,"0","10","1",null,false,null),
                new Projection.Control("shock","select","变化",null,null,"0","2","1",List.of("x"),false,null));
        for (var control:controls)
            assertThrows(ResponseStatusException.class,()->check(null,List.of(control),example.datasets()));
        var data = example.datasets().get("weights");
        for (var raw : List.of("0.4736842","1e12","0.1%","NaN")) {
            var row = new Projection.Row("one",Map.of("market","示例","baseWeight",raw,"scenarioWeight","0.50"),null,null);
            var fake = new Projection.Dataset(data.columns(),List.of(row));
            assertThrows(ResponseStatusException.class,()->check(null,List.of(),Map.of("weights",fake)));
        }
    }

    @Test void currentCellBindsOnlyStableVisibleIdsInTheExactRevision() {
        var marked = json.readValue(getClass().getResourceAsStream("current-cell.json"),Projection.class);
        var invalid = json.readValue(getClass().getResourceAsStream("invalid-current-cell.json"),Projection.class);
        var data = ResultValues.validate(marked,link,grant,json).datasets().get("weights");
        assertEquals(new Projection.CurrentCell("row1","scenarioWeight"),data.currentCell());
        assertThrows(ResponseStatusException.class,()->ResultValues.validate(invalid,link,grant,json));
        assertFalse(json.valueToTree(example).at("/datasets/weights").has("currentCell"));
        for (String row : List.of("0","row3","constructor","港股")) {
            var stale = new Projection.Dataset(data.columns(),data.rows(),new Projection.CurrentCell(row,"scenarioWeight"));
            assertThrows(ResponseStatusException.class,()->check(null,List.of(),Map.of("weights",stale)));
        }
        var missing = new Projection.Row("row1",Map.of("market","港股","baseWeight","0.5"),
                Map.of("scenarioWeight","暂缺"),null);
        var withheld = new Projection.Dataset(data.columns(),List.of(missing),data.currentCell());
        assertThrows(ResponseStatusException.class,()->check(null,List.of(),Map.of("weights",withheld)));
        var older = new ResultLink(link.messageId(),link.messageRevision(),link.turnId(),link.resultId(),
                1,1,link.headRev(),"base",false,link.privacyEpoch(),link.rightsEpoch(),link.expiresAt(),link.validUntil());
        assertThrows(ResponseStatusException.class,()->ResultValues.validate(marked,older,grant,json));
    }

    @Test void researchCommandsAreBoundToTheProjectedArchiveAndHead() {
        var research = new Projection.Research(java.util.UUID.randomUUID(),3);
        var actions = List.of(Projection.Control.action("save"),Projection.Control.action("deleteResearch"));
        var raw = new Projection(1,link,example.baseRef(),example.asOf(),example.freshness(),false,
                example.sourceLabels(),example.summaryMarkdown(),null,example.datasets(),actions,example.evidence(),null,research);
        var access = new ResultProvider.Access(grant.baseRef(),grant.status(),grant.privacyEpoch(),
                grant.rightsEpoch(),grant.expiresAt(),false);
        var safe = ResultValues.validate(raw,link,access,json);
        assertEquals(research,safe.research());
        assertThrows(ResponseStatusException.class,()->check(null,actions,example.datasets()));
        for (var action : actions) {
            var id = research.researchId().toString();
            ResultValues.command(safe,action.id(),Map.of("researchId",id,"expectedHead","3"));
            assertThrows(ResponseStatusException.class,()->ResultValues.command(safe,action.id(),
                    Map.of("researchId",java.util.UUID.randomUUID().toString(),"expectedHead","3")));
            var conflict = assertThrows(ResponseStatusException.class,()->ResultValues.command(safe,action.id(),
                    Map.of("researchId",id,"expectedHead","2")));
            assertEquals(409,conflict.getStatusCode().value());
        }
    }

    @Test void invalidWireSampleNeverReachesTheProvider() {
        var request = ResultRequest.command(json.readTree(getClass().getResourceAsStream("invalid-command.json")));
        assertThrows(ResponseStatusException.class,()->ResultValues.command(example,request.kind(),request.inputs()));
        assertThrows(ResponseStatusException.class,()->ResultValues.command(example,"save",Map.of()));
        assertThrows(ResponseStatusException.class,()->ResultValues.command(example,"hide",Map.of("amount","100")));
    }

    @Test void exportedMarkdownCannotTurnAnUntrustedCellIntoAnActiveLink() {
        var column = new Projection.Column("title","text",null,"text","证据",null);
        var row = new Projection.Row("r",Map.of("title","![x](https://invalid.example/) <img src=x>"),null,null);
        var view = check(null,List.of(),Map.of("data",new Projection.Dataset(List.of(column),List.of(row))));
        var exported = ResultValues.render(view,true);
        assertFalse(exported.contains("!["));
        var parsed = org.commonmark.parser.Parser.builder().build().parse(exported);
        var html = org.commonmark.renderer.html.HtmlRenderer.builder().build().render(parsed);
        assertFalse(html.contains("<img"));
        assertFalse(html.contains("href="));
        assertTrue(html.contains("&lt;img"));
        assertFalse(exported.contains("https:"));
        assertFalse(exported.contains("untrusted-copy"));
    }
}
