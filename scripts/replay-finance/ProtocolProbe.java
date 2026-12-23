package com.linkmind.conversation.result;

import tools.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static com.linkmind.finance.input.ContractProbe.*;
import static org.junit.jupiter.api.Assertions.*;

public final class ProtocolProbe {
    public static void run(JsonNode data) {
        var projection=JSON.treeToValue(data.get("projection"),Projection.class);
        checkCase("V wire",()->{
            assertTrue(projection.hidden());
            assertEquals(projection.plan(),ResultPlan.validate(projection.plan().toString(),projection));
            assertEquals(data.at("/rounds/1/hk").asString(),projection.datasets().get("weights")
                    .rows().getFirst().cells().get("scenarioWeight"));
            assertTrue(projection.summaryMarkdown().contains("4.74%"));
        });
        int n=0;
        for (var raw:data.get("badPlans")) {
            checkCase("A6 invalid plan "+(++n),()->assertNull(ResultPlan.validate(raw.asString(),projection)));
        }
        assertTrue(n>=32);
        var command=JSON.createObjectNode().put("commandId","00000000-0000-4000-8000-000000000021")
                .put("expectedRev",2).put("baseRef",projection.baseRef().toString()).put("privacyEpoch",3)
                .put("kind","apply");
        command.putObject("inputs").put("hkPriceShock","0.10");
        checkCase("A15 valid command",()->assertEquals("apply",ResultRequest.command(command).kind()));
        for (var key:new String[]{"plan","owner","scope","grantVersion","recipient","resultId"})
            checkCase("A15 injected "+key,()->assertThrows(IllegalArgumentException.class,
                    ()->ResultRequest.command(command.deepCopy().put(key,"Q"))));
        checkCase("A15 duplicate command key",()->{
            var raw="{\"kind\":\"hide\","+command.toString().substring(1);
            assertThrows(IllegalArgumentException.class,()->ResultRequest.read(
                    new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8))));
        });
        checkCase("A15 numeric input",()->{
            var wrong=command.deepCopy();
            wrong.putObject("inputs").put("hkPriceShock",0.1);
            assertThrows(IllegalArgumentException.class,()->ResultRequest.command(wrong));
        });
    }
}
