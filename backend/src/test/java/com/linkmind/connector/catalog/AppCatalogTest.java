package com.linkmind.connector.catalog;

import com.linkmind.connector.protocol.ConnectorHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AppCatalogTest {
    private static final String LISTING = """
            {"servers":[{"_meta":{"io.modelcontextprotocol.registry/official":{"status":"active","isLatest":true}},
                         "server":{"name":"example.org/test","title":"Example","description":"A sample",
                                   "remotes":[{"type":"sse","url":"https://example.org/sse"},
                                              {"type":"streamable-http","url":"http://127.0.0.1:80/mcp"},
                                              {"type":"streamable-http","url":"https://example.org/mcp"}]}},
                        {"_meta":{"io.modelcontextprotocol.registry/official":{"status":"deleted"}},
                         "server":{"name":"another.example/test",
                                   "remotes":[{"type":"streamable-http","url":"https://another.example/mcp"}]}}],
              "metadata":{"count":2,"nextCursor":"next"}}
            """;

    private static final class Registry extends ConnectorHttp {
        String lastUrl;
        boolean offline;
        Registry() { super(""); }
        @Override public Response send(String method,String url,Map<String,String> headers,String body) {
            assertEquals("GET",method);
            assertTrue(url.startsWith("https://registry.modelcontextprotocol.io/v0.1/servers?"));
            lastUrl=url;
            return offline ? new Response(503,Map.of(),"") : new Response(200,Map.of(),LISTING);
        }
    }

    private final Registry http = new Registry();
    private final ObjectMapper json = new ObjectMapper();

    @AfterEach void close() throws IOException { http.close(); }

    @Test void bundleBindsOnlyTheSixTrustedMcpAddresses() {
        var catalog=new AppCatalog(http,json,"");
        var bundle=catalog.bundle("hithink-a-share");
        assertEquals(6,bundle.services().size());
        assertTrue(bundle.services().stream().allMatch(s->s.endpoint().startsWith("https://fuyao.aicubes.cn/mcp/")));
        assertNull(catalog.bundle("github"));
        assertEquals(1,catalog.search("同花顺",false).apps().size());
        assertEquals("hithink-fund",catalog.search("公募基金",false).apps().getFirst().id());
        assertEquals("NONE",catalog.presetAuth().get(catalog.require("openai-docs").endpoint()));
        assertEquals("OAUTH",catalog.presetAuth().get(catalog.require("linear").endpoint()));
        assertFalse(catalog.presetAuth().containsKey(bundle.services().getFirst().endpoint()));
    }

    @Test void serviceDocumentationCannotOverrideLiveParameterTypesOrChoices() {
        var catalog=new AppCatalog(http,json,"");
        var p=json.createObjectNode().put("type","string").put("description","报告类型");
        assertTrue(catalog.parameterNote("hithink-fund","report_type",p).contains("quarter"));
        assertEquals("",catalog.parameterNote("hithink-index","report_type",p));
        assertEquals("",catalog.parameterNote(null,"report_type",p));
        assertEquals("",catalog.parameterNote("hithink-fund","report_type",p.put("type","integer")));
        p.put("type","string").put("description","only annual");
        assertEquals("",catalog.parameterNote("hithink-fund","report_type",p));
        p.put("description","报告类型").putArray("enum").add("other");
        assertEquals("",catalog.parameterNote("hithink-fund","report_type",p));
    }

    @Test void outputDocumentationIsScopedAndRetiresWithChangedMetadata() {
        var catalog=new AppCatalog(http,json,"");
        String name="get_futures_contracts_detail",live="期货合约详情。";
        assertTrue(catalog.description("hithink-futures",name,live).contains("最后交易日"));
        assertEquals(live,catalog.description("custom",name,live));
        assertEquals(live,catalog.description("hithink-futures","other",live));
        assertEquals("新版",catalog.description("hithink-futures",name,"新版"));
    }

    @Test void offlineIsDefaultAndUnknownIdsHaveNoImplicitAuthority() {
        var catalog = new AppCatalog(http,json,"");
        assertTrue(catalog.search("项目",false).apps().size()>=2);
        assertEquals("linear",catalog.search("LINEAR",false).apps().getFirst().id());
        assertThrows(IllegalArgumentException.class,() -> catalog.require("https://arbitrary.example/mcp"));
        assertNotNull(catalog.search("资料",true).warning());
        assertNull(http.lastUrl);
    }

    @Test void workspaceCatalogResolvesLocally() {
        var catalog=new AppCatalog(http,json,"");
        for (var id : java.util.List.of("github","gmail","google-calendar","google-drive","slack","asana"))
            assertTrue(catalog.requiredClients().contains(catalog.require(id).endpoint()));
        assertFalse(catalog.requiredClients().contains(catalog.require("linear").endpoint()));
        var calendar=catalog.require("google-calendar");
        var drive=catalog.require("google-drive");
        assertEquals("https://calendarmcp.googleapis.com/mcp/v1",calendar.endpoint());
        assertEquals("https://drivemcp.googleapis.com/mcp/v1",drive.endpoint());
        assertEquals(calendar,catalog.search("日历",false).apps().getFirst());
        assertEquals(drive,catalog.search("云盘",false).apps().getFirst());
        for (var app : java.util.List.of(calendar,drive,catalog.require("gmail"))) {
            assertEquals(app,catalog.search(app.name(),false).apps().getFirst());
        }
        assertNull(http.lastUrl);
    }

    @Test void optInRegistryOnlyAcceptsSupportedActiveRemoteEntries() {
        var catalog = new AppCatalog(http,json,"");
        var result = catalog.search("Example & utility",true);
        assertTrue(http.lastUrl.endsWith("search=example+%26+utility"));
        assertEquals(1,result.apps().size());
        var app = result.apps().getFirst();
        assertEquals("https://example.org/mcp",app.endpoint());
        assertTrue(app.provider().contains("example.org/test"));
        assertEquals(app,catalog.require(app.id()));
        assertNotNull(result.warning());
        http.offline = true;
        var partial = catalog.search("Linear",true);
        assertNotNull(partial.warning());
        assertEquals(1,partial.apps().size());
        assertEquals("linear",partial.apps().getFirst().id());
    }

    @Test void largeLocalDirectoryIsBoundedAndSearchable(@TempDir Path temp) throws IOException {
        var rows=json.createArrayNode();
        for (int i=0;i<1000;i++) {
            rows.addObject().put("id","entry-"+i).put("name","Entry "+i).put("endpoint","https://service.example/"+i);
        }
        var file=temp.resolve("services.json");
        Files.writeString(file,rows.toString());
        var catalog=new AppCatalog(http,json,file.toString());
        assertEquals(50,catalog.search("entry",false).apps().size());
        assertEquals("entry-999",catalog.search("Entry 999",false).apps().getFirst().id());
        assertNull(http.lastUrl);
        rows.add(rows.get(0));
        Files.writeString(file,rows.toString());
        Files.setLastModifiedTime(file,java.nio.file.attribute.FileTime.fromMillis(1));
        assertNotNull(catalog.search("entry",false).warning());
        assertThrows(IllegalArgumentException.class, () -> catalog.require("entry-999"));
        assertEquals("linear",catalog.require("linear").id());
        var malformed=new AppCatalog(http,json,file.toString());
        assertNotNull(malformed.search("entry",false).warning());
        assertEquals("linear",malformed.require("linear").id());
    }
}
