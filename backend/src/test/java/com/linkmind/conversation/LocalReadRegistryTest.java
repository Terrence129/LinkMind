package com.linkmind.conversation;

import com.linkmind.conversation.LocalReadTool.Scope;
import com.linkmind.model.ModelClient.Definition;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LocalReadRegistryTest {
    private final ObjectMapper json = new ObjectMapper();
    private final WorkSearch search = new WorkSearch(null, json);
    private final LocalReadRegistry registry = new LocalReadRegistry(List.of(search));
    private final Scope main = new Scope("owner", UUID.randomUUID(), "MAIN", 7);

    @Test void onlyExactDeclarationsInTheCurrentAudienceResolve() {
        var definitions = new ArrayList<Definition>();
        registry.declare(main, definitions);
        var original = search.definition();
        assertEquals(List.of(original), definitions);
        assertSame(search, registry.resolve(main, original).orElseThrow());
        assertThrows(IllegalStateException.class, () -> registry.declare(main, definitions));
        assertThrows(IllegalStateException.class, () -> new LocalReadRegistry(List.of(search, search)));
        for (String entry : List.of("CHAT", "WORKER", "WECHAT")) {
            var other = new Scope(main.owner(), UUID.randomUUID(), entry, main.grantVersion());
            definitions.clear();
            registry.declare(other, definitions);
            assertTrue(definitions.isEmpty());
            assertTrue(registry.resolve(other, original).isEmpty());
        }
        for (var changed : List.of(
                new Definition(original.name(), original.description(), original.parameters(), original.version() + 1),
                new Definition(original.name(), original.description(), json.createObjectNode(), original.version()),
                new Definition("unknown", original.description(), original.parameters(), original.version()))) {
            assertTrue(registry.resolve(main, changed).isEmpty());
        }
    }

    @Test void searchDoesNotAcceptScopeOrInvalidOffsetsFromModel() {
        for (String raw : List.of("{}", "{\"query\":\"\",\"offset\":-1}",
                "{\"query\":\"\",\"offset\":1.5}", "{\"query\":\"\",\"offset\":0,\"owner\":\"other\"}")) {
            assertTrue(search.read(main, json.readTree(raw)).isEmpty());
        }
    }
}
