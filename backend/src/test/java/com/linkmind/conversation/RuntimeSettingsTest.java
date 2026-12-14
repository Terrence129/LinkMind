package com.linkmind.conversation;

import com.linkmind.model.ModelCatalog.Protocol;
import com.linkmind.model.ModelCatalog.Settings;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.support.ResourcePropertySource;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeSettingsTest {
    @Test void reservedCostBoundsReportedUsageIncludingLongAndCachedInput() {
        var rate = new RuntimeSettings.Capacity(16384,2048,9000,BigDecimal.ONE,BigDecimal.TEN,8000,BigDecimal.TWO);
        var maximum = rate.maximumCost(512);
        assertEquals(0,new BigDecimal("0.04368").compareTo(maximum));
        var usage = new ObjectMapper().createObjectNode().put("prompt_tokens",9000).put("completion_tokens",512);
        assertTrue(rate.estimateCost(usage).compareTo(maximum)<0);
        usage.put("prompt_cache_hit_tokens",9000);
        assertEquals(0,rate.estimateCost(usage).compareTo(maximum));
        assertNull(rate.maximumCost(2049));
        assertNull(new RuntimeSettings.Capacity(16384,2048,null,null,null,null,null).maximumCost(512));
    }

    @Test void entryLimitsNarrowBudgetsAndSurviveQueueing() throws IOException {
        var json = new ObjectMapper();
        var env = new StandardEnvironment();
        env.getPropertySources().addLast(new ResourcePropertySource("classpath:application.properties"));
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "linkmind.runtime.external.steps", "7", "linkmind.runtime.external.seconds", "34",
                "linkmind.runtime.external.searches", "5", "linkmind.runtime.stalled-batches", "2")));
        var runtime = new RuntimeSettings(null, json, env);
        var old = json.readValue("""
                {"url":"","protocol":"DEEPSEEK_CHAT","maxSteps":100,"turnSeconds":300,"idleSeconds":20}
                """, Settings.class);
        var channel = runtime.bounded("EXTERNAL", old);
        assertEquals(7, channel.maxSteps());
        assertEquals(34, channel.turnSeconds());
        assertEquals(new RuntimeSettings.ReadLimits(5, 2), channel.readLimits());
        var frozen = json.readValue(json.writeValueAsString(channel), Settings.class);
        assertEquals(channel, runtime.bounded("EXTERNAL", frozen));
        var smaller = new Settings("", 10, Protocol.OPENAI_RESPONSES, false, 1, 1);
        for (String entry : new String[]{"MAIN", "CHAT", "EXTERNAL", "WORKER"}) {
            var snapshot = runtime.bounded(entry, smaller);
            assertEquals(1, snapshot.maxSteps());
            assertEquals(1, snapshot.turnSeconds());
            assertNotNull(snapshot.readLimits());
        }
    }
}
