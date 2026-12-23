package com.linkmind.finance;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.finance.calculation.*;
import com.linkmind.finance.data.evidence.Quality;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class FinancialAnalysisV2Test {
    private static final String REQUEST="""
            {"method":"quarter","version":"2","operands":[{"role":"current","literal":{
                "author":"assistant","basis":"assume full recovery","quantity":{"metric":"operatingCash",
                "value":"1.25","scale":1000,"unit":"money","currency":"CNY","scope":"consolidated",
                "subject":"example","comparabilityId":"original","period":{"fiscalYear":2025,"quarter":1,
                "start":"2025-01-01","end":"2025-03-31","basis":"ytd"}}}}]}
            """;
    private final ObjectMapper json=new ObjectMapper();

    private CalcInput parse(String input) { return CalculationRequest.parse(json.readTree(input),List.of()); }

    @Test void onlyTheOwnerGetsOneDefinitionWithCompatibleLegacyAndCalculationFields() {
        var analysis=new FinancialAnalysis(null,json);
        var scope=new AgentTool.Scope(null,"CHAT",1,false,true,false);
        var v2=analysis.definition(scope);
        assertEquals(2,v2.version());
        assertEquals("financial_analysis",v2.name());
        assertTrue(v2.parameters().path("properties").has("periods"));
        assertTrue(v2.parameters().path("properties").has("operands"));
        assertFalse(analysis.definition().parameters().path("properties").has("operands"));
        assertEquals(1,analysis.definition().version());
        for (var entry:List.of("WORKER","GROUP","SHARED")) {
            var unauthorized=new AgentTool.Scope(null,entry,1,false,true,false);
            assertEquals("SKIPPED",analysis.execute(unauthorized,null,1,UUID.randomUUID(),json.readTree(REQUEST)).state());
        }
        var node=Calculations.evaluate(parse(REQUEST),VerifiedFacts.empty()).nodes().getLast();
        assertEquals("1250",node.value());
        assertTrue(node.quality().flags().contains(Quality.Flag.UNVERIFIED));
    }

    @Test void noClientSuppliedAuthorityOrAmbiguousSources() {
        for (var input:List.of(REQUEST.replace("assistant","user"),REQUEST.replace("assistant","provider"),
                REQUEST.replace("\"current\"","\"current\",\"nodeId\":\"other\""),
                REQUEST.replace("\"current\"","\"current\",\"rightsVersion\":1"),
                REQUEST.replace("\"2\"","2"),REQUEST.replace("1000","1000.5"),
                REQUEST.replace("\"1.25\"","1.25"),REQUEST.replace("1.25","1.25e3"),
                REQUEST.replace("\"method\"","\"entity\":\"name\",\"method\""),
                REQUEST.replace("\"scale\"","\"quality\":\"available\",\"scale\""),
                REQUEST.replace("\"scale\"","\"scaleOverride\":1,\"scale\"")))
            assertThrows(IllegalArgumentException.class,()->parse(input));
        var field="""
                {"method":"quarter","version":"2","operands":[{"role":"current",
                  "field":{"metric":"operatingCash","end":"2025-03-31"}}]}
                """;
        assertThrows(IllegalArgumentException.class,()->parse(field));
        var node=parse("""
                {"method":"quarter","version":"2","operands":[{"role":"current","nodeId":"singleQuarter"}]}
                """);
        assertThrows(IllegalArgumentException.class,()->Calculations.evaluate(node,VerifiedFacts.empty()));
    }
}
