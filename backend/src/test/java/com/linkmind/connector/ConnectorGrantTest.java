package com.linkmind.connector;

import com.linkmind.connector.ConnectorMapper.Account;
import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.catalog.ConnectorDirectory;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.connector.oauth.ConnectorOAuth;
import com.linkmind.connector.oauth.ConnectorOAuthMapper;
import com.linkmind.connector.protocol.ConnectorHttp;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ConnectorGrantTest {
    private final ObjectMapper json=new ObjectMapper();
    private final Map<UUID,Account> rows=new LinkedHashMap<>();
    private final ConnectorMapper mapper=(ConnectorMapper) Proxy.newProxyInstance(
            ConnectorMapper.class.getClassLoader(),new Class<?>[]{ConnectorMapper.class},(proxy,method,args)-> {
                if (!"user".equals(args[0])) throw new AssertionError("unexpected owner");
                return switch (method.getName()) {
                    case "accounts" -> List.copyOf(rows.values());
                    case "lock","account" -> Optional.ofNullable(rows.get((UUID) args[1]));
                    default -> throw new AssertionError(method.getName());
                };
            });
    private final Connections connections=new Connections(mapper,null,null,null,null,null,json,null);

    private String grant(UUID id,long version,String account,boolean allowed) {
        String tools="""
                [{"name":"lookup","description":"Find an item","inputSchema":{"type":"object"},"readOnly":true}]
                """;
        var row=new Account(id,"user","Service",account,"https://example.org/mcp","NONE",null,null,
                "READY",version,tools,allowed?"[\"lookup\"]":"[]","[]",null);
        rows.put(id,row);
        return Connections.key(connections.view(row),0);
    }

    // OpenClaw tool-search and selection regression cases, ported to a versioned account grant.
    @Test void bareNamesAreAmbiguousAndOldExactKeysCannotRestoreAccess() {
        var id=UUID.randomUUID();
        var first=grant(id,1,"work",true);
        var second=grant(UUID.randomUUID(),1,"personal",true);
        assertThrows(IllegalArgumentException.class,()->connections.resolve("user","lookup",false));
        assertEquals("work",connections.resolve("user",first,false).account().account());
        assertEquals("personal",connections.resolve("user",second,true).account().account());
        var narrowed=grant(id,2,"work",false);
        assertThrows(IllegalArgumentException.class,()->connections.resolve("user",first,true));
        assertThrows(IllegalArgumentException.class,()->connections.resolve("user",narrowed,true));
        assertFalse(connections.resolve("user",second,false).automatic());
    }

    // Hermes connector bridge: a broken source must not suppress authorized local matches.
    @Test void failedDirectoryRetainsOnlyGrantedToolsAndBoundsSearchResults() throws Exception {
        var http=new ConnectorHttp("");
        try {
            var catalog=new AppCatalog(http,json,"") {
                @Override public Results search(String query,boolean remote) {
                    assertFalse(remote);
                    throw new IllegalArgumentException("simulated outage");
                }
            };
            var search=new ConnectorDirectory(connections,catalog,json,true);
            grant(UUID.randomUUID(),1,"private",false);
            for (int i=0;i<11;i++) grant(UUID.randomUUID(),1,"team-"+i,true);
            var page=search.search("user","lookup",0);
            assertEquals(10,page.path("tools").size());
            assertEquals(10,page.path("nextOffset").asInt());
            assertTrue(page.has("warning"));
            assertFalse(page.toString().contains("private"));
            assertFalse(page.toString().contains("inputSchema"));
            var end=search.search("user","lookup",10);
            assertEquals(1,end.path("tools").size());
            assertFalse(end.has("nextOffset"));
        } finally { http.close(); }
    }

    @Test void missingAuthorizationShowsRecoveryInsteadOfOfferingTools() {
        var id=UUID.randomUUID();
        grant(id,1,"personal",true);
        var original=rows.get(id);
        rows.put(id,new Account(id,"user","Service","personal",original.endpoint(),"OAUTH","ref",null,
                "READY",1,original.tools(),original.allowed(),"[]",null));
        var store=(ConnectorOAuthMapper) Proxy.newProxyInstance(ConnectorOAuthMapper.class.getClassLoader(),
                new Class<?>[]{ConnectorOAuthMapper.class},(proxy,method,args)->{
                    assertEquals("active",method.getName());
                    assertArrayEquals(new Object[]{"user","ref"},args);
                    return Optional.empty();
                });
        var oauth=new ConnectorOAuth(null,null,null,store,json,"https://example.org");
        var service=new Connections(mapper,null,null,null,oauth,null,json,null);
        var view=service.list("user").getFirst();
        assertEquals("INVALID",view.status());
        assertTrue(view.tools().isEmpty());
        assertTrue(view.error().contains("重新认证"));
        var directory=new ConnectorDirectory(service,new AppCatalog(null,json,""),json,false);
        var hit=directory.search("user","Service",0).path("tools").path(0);
        assertEquals(view.error(),hit.path("detail").asString());
        assertFalse(hit.has("id"));
    }

    @Test void credentialsAreBoundToTheExactOwnerAndConnection() {
        var vault=new ConnectorVault(Base64.getEncoder().encodeToString(new byte[32]),"unused");
        String raw=UUID.randomUUID().toString();
        String ciphertext=vault.seal("bearer/alice/1",raw);
        assertFalse(ciphertext.contains(raw));
        assertNotEquals(ciphertext,vault.seal("bearer/alice/1",raw));
        assertEquals(raw,vault.open("bearer/alice/1",ciphertext));
        assertThrows(IllegalStateException.class,()->vault.open("bearer/bob/1",ciphertext));
        assertThrows(IllegalStateException.class,()->vault.open("bearer/alice/2",ciphertext));
        byte[] changed=Base64.getDecoder().decode(ciphertext);
        changed[changed.length-1]^=1;
        assertThrows(IllegalStateException.class,()->vault.open("bearer/alice/1",Base64.getEncoder().encodeToString(changed)));
    }
}
