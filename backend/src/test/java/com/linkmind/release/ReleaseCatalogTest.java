package com.linkmind.release;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.turn.Turn;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ReleaseCatalogTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void contentContract() throws Exception {
        var catalog = new ReleaseCatalog(json);
        assertTrue(ReleaseCatalog.compare("1.10.0","1.9.1") > 0);
        assertThrows(IllegalArgumentException.class, () -> ReleaseCatalog.chapters("## a Title\nx\n## a Again\ny"));
        assertThrows(IllegalArgumentException.class, () -> ReleaseCatalog.chapters("## a Title\n"));
        assertTrue(catalog.find("../engineering").isEmpty());
        assertTrue(catalog.find("1.0.0").isEmpty());
        assertEquals(catalog.published.getFirst(), catalog.find("current").orElseThrow());
        for (var entry : catalog.published) {
            var links = Pattern.compile("\\]\\(([^)]+)\\)").matcher(entry.body());
            while (links.find()) assertTrue(Set.of("#memory","#models","#connections","#activity").contains(links.group(1)));
            for (var chapter : entry.chapters()) {
                assertEquals(0, (chapter.body().split("```",-1).length - 1) % 2, chapter.id());
                var examples = Pattern.compile("(?s)```json\\s+(.*?)```").matcher(chapter.body());
                while (examples.find()) assertTrue(json.readTree(examples.group(1)).isObject());
            }
        }
    }

    private Scope scope(String owner, String entry) {
        return new Scope(new Turn(UUID.randomUUID(), UUID.randomUUID(), owner, null, null, null), entry, 1, false, true, false);
    }

    @Test
    void toolsKeepPublicAndPrivateSeparate() throws Exception {
        var mapper = (ReleaseMapper) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ReleaseMapper.class}, (proxy, method, params) -> method.getName().equals("hasOwnerInput"));
        var tools = new ReleaseTools(json, new ReleaseCatalog(json), new ReleaseAccess("creator", mapper, null));
        var engineering = tools.engineeringNotes();
        var product = tools.productNotes();
        var owner = scope("creator","MAIN");
        var guest = scope("other","CHAT");
        assertFalse(engineering.available(guest));
        assertFalse(engineering.available(scope("creator","WORKER")));
        assertFalse(engineering.available(scope("other","EXTERNAL")));
        assertFalse(engineering.available(scope("creator","EXTERNAL")));
        assertTrue(engineering.transientReceipt());
        assertFalse(product.available(scope("creator","WORKER")));
        var args = json.createObjectNode().put("version","1.1.0").put("search","").put("offset",0);
        assertFalse(product.read(guest,args).orElseThrow().toString().contains("ConversationScheduler"));
        args.put("section","runtime");
        assertTrue(product.read(guest,args).isEmpty());
        assertTrue(engineering.read(guest,args).isEmpty());
        assertTrue(engineering.read(owner,args).orElseThrow().path("chapter").path("body").asString().contains("ConversationScheduler"));
        args.put("section","").put("search","ConversationScheduler");
        assertTrue(engineering.read(owner,args).orElseThrow().path("chapters").size() > 0);
        args.put("version","history");
        assertTrue(engineering.read(owner,args).orElseThrow().path("versions").size() > 0);
        args.put("version","since:1.1.0");
        assertFalse(engineering.read(owner,args).orElseThrow().toString().contains("\"version\":\"1.1.0\""));
    }
}
