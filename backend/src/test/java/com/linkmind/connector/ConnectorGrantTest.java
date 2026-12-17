package com.linkmind.connector;

import com.linkmind.connector.ConnectorMapper.Account;
import com.linkmind.connector.catalog.AppCatalog;
import com.linkmind.connector.catalog.ConnectorDirectory;
import com.linkmind.connector.oauth.ConnectorVault;
import com.linkmind.connector.oauth.ConnectorOAuth;
import com.linkmind.connector.oauth.ConnectorOAuthMapper;
import com.linkmind.connector.protocol.ConnectorHttp;
import com.linkmind.connector.protocol.ConnectorTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ConnectorGrantTest {
    private final ObjectMapper json=new ObjectMapper();
    private final ConnectorHttp directoryHttp=new ConnectorHttp("");
    @AfterEach void close() throws java.io.IOException { directoryHttp.close(); }

    private int accountLoads;
    private final Map<UUID,Account> rows=new LinkedHashMap<>();
    private final ConnectorMapper mapper=(ConnectorMapper) Proxy.newProxyInstance(
            ConnectorMapper.class.getClassLoader(),new Class<?>[]{ConnectorMapper.class},(proxy,method,args)-> {
                if (args[0] instanceof Account row && Set.of("create","change").contains(method.getName())) {
                    assertEquals("user",row.owner());
                    rows.put(row.id(),row);
                    return 1;
                }
                if ("retire".equals(method.getName())) return 0;
                if (!"user".equals(args[0])) throw new AssertionError("unexpected owner");
                return switch (method.getName()) {
                    case "approval" -> Optional.empty();
                    case "revisions" -> rows.values().stream()
                            .filter(a->!(boolean)args[1] || "READY".equals(a.status()))
                            .map(a->new ConnectorMapper.Revision(a.id(),a.version())).toList();
                    case "accounts" -> {
                        accountLoads++;
                        yield rows.values().stream().filter(a->((List<?>)args[1]).contains(a.id())).toList();
                    }
                    case "lock","account" -> Optional.ofNullable(rows.get((UUID) args[1]));
                    default -> throw new AssertionError(method.getName());
                };
            });
    private final Connections connections=new Connections(mapper,null,null,null,null,null,json,null);

    @Test void failedLoginStartNeverCreatesOrRetiresAGrant() throws Exception {
        var http=new ConnectorHttp("");
        try {
            var oauth=new ConnectorOAuth(null,http,null,null,json,"https://example.org") {
                @Override public String start(String owner,String endpoint,String ref) {
                    throw new IllegalArgumentException("unavailable");
                }
            };
            var service=new Connections(mapper,null,http,null,oauth,null,json,null);
            var setup=new Connections.Setup(null,"App","team","https://example.org/mcp","OAUTH",null,null,null);
            assertThrows(IllegalArgumentException.class,()->service.add("user",setup));
            assertTrue(rows.isEmpty());
            var id=UUID.randomUUID();
            var original=new Account(id,"user","App","team",setup.endpoint(),"OAUTH","old",null,
                    "READY",1,"[]","[]","[]",null,false,null,null);
            rows.put(id,original);
            var change=new Connections.Change(1,null,null,null,null,true);
            assertThrows(IllegalArgumentException.class,()->service.change("user",id,"authorize",change));
            assertSame(original,rows.get(id));
        } finally { http.close(); }
    }

    @Test void firstSuccessfulDiscoveryEnablesAllAndOnlyAutomatesReadsOnce() throws Exception {
        var http=new ConnectorHttp("");
        try {
            var transport=new ConnectorTransport(http) {
                int attempts;
                @Override public List<Tool> discover(String endpoint,com.linkmind.connector.protocol.Credential token,String spec) {
                    if (++attempts==1) throw new AuthRequired();
                    var schema=json.createObjectNode().put("type","object");
                    return List.of(new Tool("write","",schema,false),new Tool("read","",schema,true));
                }
            };
            var tx=new TransactionTemplate() {
                @Override public <T> T execute(TransactionCallback<T> action) { return action.doInTransaction(null); }
            };
            var service=new Connections(mapper,transport,http,null,null,null,json,tx);
            var setup=new Connections.Setup(null,"App","team","https://example.org/mcp","NONE",null,null,null);
            var failed=service.add("user",setup).connection();
            assertEquals("INVALID",failed.status());
            var refresh=new Connections.Change(failed.version(),null,null,null,null,null);
            var ready=service.change("user",failed.id(),"refresh",refresh).connection();
            assertEquals("READY",ready.status());
            assertEquals(List.of("read","write"),ready.allowed());
            assertEquals(List.of("read"),ready.automatic());
            assertFalse(rows.get(ready.id()).initialDiscovery());
            var narrow=new Connections.Change(ready.version(),List.of("read"),List.of(),null,null,null);
            service.change("user",ready.id(),"activate",narrow);
            var refreshed=service.change("user",ready.id(),"refresh",refresh).connection();
            assertEquals(List.of("read"),refreshed.allowed());
            assertTrue(refreshed.automatic().isEmpty());
        } finally { http.close(); }
    }

    @Test void onlyExplicitReauthorizationCanRestoreAllTools() throws Exception {
        var http=new ConnectorHttp("");
        try {
            var transport=new ConnectorTransport(http) {
                @Override public List<Tool> discover(String endpoint,com.linkmind.connector.protocol.Credential token,String spec) {
                    var schema=json.createObjectNode().put("type","object");
                    return List.of(new Tool("update","",schema,false),new Tool("list","",schema,true));
                }
            };
            var tx=new TransactionTemplate() {
                @Override public <T> T execute(TransactionCallback<T> action) { return action.doInTransaction(null); }
            };
            var vault=new ConnectorVault(Base64.getEncoder().encodeToString(new byte[32]),"unused");
            var service=new Connections(mapper,transport,http,vault,null,null,json,tx);
            var setup=new Connections.Setup(null,"App","team","https://example.org/mcp","TOKEN","token",null,null);
            var a=service.add("user",setup).connection();
            for (Boolean enable:Arrays.asList(null,false,true)) {
                var change=new Connections.Change(a.version(),null,null,null,"new-token",enable);
                a=service.change("user",a.id(),"authorize",change).connection();
                assertEquals(Boolean.TRUE.equals(enable)?"READY":"REVIEW",a.status());
                assertFalse(rows.get(a.id()).initialDiscovery());
            }
            assertEquals(List.of("list","update"),a.allowed());
            assertEquals(List.of("list"),a.automatic());
        } finally { http.close(); }
    }

    private String grant(UUID id,long version,String account,boolean allowed) {
        String tools="""
                [{"name":"lookup","description":"Find an item","inputSchema":{"type":"object"},"readOnly":true}]
                """;
        var row=new Account(id,"user","Service",account,"https://example.org/mcp","NONE",null,null,
                "READY",version,tools,allowed?"[\"lookup\"]":"[]","[]",null,false,null,null);
        rows.put(id,row);
        return Connections.key(connections.view(row),0);
    }

    @Test void onlyMatchingContractsAtTheSameGatewayShareAppPreferences() {
        java.util.function.BiFunction<String,String,Account> account=(label,spec)->
                new Account(UUID.randomUUID(),"user","Gateway",label,"https://example.org/api","TOKEN",null,
                        spec,"READY",1,"[]","[]","[]",null,false,null,null);
        String scope=connections.appScope(account.apply("work","specA"));
        assertEquals(scope,connections.appScope(account.apply("personal","specA")));
        assertNotEquals(scope,connections.appScope(account.apply("work","specB")));
        assertNotEquals(scope,connections.appScope(account.apply("work",null)));
    }

    @Test void searchReusesOnlyTheCurrentVersionOfAnAccount() {
        var id=UUID.randomUUID();
        grant(id,1,"work",true);
        assertEquals(1,connections.forAgent("user",true).getFirst().allowed().size());
        assertEquals(1,connections.list("user").getFirst().allowed().size());
        assertEquals(1,accountLoads);
        grant(id,2,"work",false);
        assertTrue(connections.list("user").getFirst().allowed().isEmpty());
        assertEquals(2,accountLoads);
        rows.clear();
        assertTrue(connections.forAgent("user",true).isEmpty());
    }

    // OpenClaw tool-search and selection regression cases, ported to a versioned account grant.
    @Test void bareNamesAreAmbiguousAndOldExactKeysCannotRestoreAccess() {
        var id=UUID.randomUUID();
        var first=grant(id,1,"work",true);
        var second=grant(UUID.randomUUID(),1,"personal",true);
        assertThrows(IllegalArgumentException.class,()->connections.resolve("user","lookup",false));
        assertEquals("work",connections.resolve("user",first,false).account().account());
        assertEquals("personal",connections.resolve("user",second,true).account().account());
        var account=connections.view(rows.get(id));
        var choice=Connections.descriptor(account,account.tools().getFirst());
        assertEquals(first,connections.describe("user",choice).key());
        assertThrows(IllegalArgumentException.class,()->connections.resolve("user",choice,true));
        var narrowed=grant(id,2,"work",false);
        assertThrows(IllegalArgumentException.class,()->connections.describe("user",choice));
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
            var page=search.search("user","lookup",0,"");
            assertEquals(10,page.path("tools").size());
            assertEquals(10,page.path("nextOffset").asInt());
            assertTrue(page.has("warning"));
            assertFalse(page.toString().contains("private"));
            assertFalse(page.toString().contains("inputSchema"));
            var choice=page.at("/tools/0");
            var next=choice.path("connector_search");
            assertEquals("lookup",next.path("query").asString());
            assertEquals(0,next.path("offset").asInt(-1));
            assertFalse(choice.has("id"));
            assertTrue(page.has("accountScope"));
            var scoped=search.search("user","lookup",0,next.path("account").asString());
            assertEquals(1,scoped.path("tools").size());
            assertFalse(scoped.at("/tools/0").has("endpoint"));
            assertFalse(scoped.has("accountScope"));
            var selected=connections.resolve("user",scoped.at("/tools/0/id").asString(),false);
            assertEquals(choice.path("account").asString(),selected.account().account());
            assertTrue(search.search("user","lookup",0,"private").path("tools").isEmpty());
            var end=search.search("user","lookup",10,"");
            assertEquals(1,end.path("tools").size());
            assertFalse(end.has("nextOffset"));
        } finally { http.close(); }
    }

    @Test void sourceNamesScopeSearchWithoutChoosingBetweenAccounts() {
        var directory=new ConnectorDirectory(connections,new AppCatalog(directoryHttp,json,""),json,false);
        grant(UUID.randomUUID(),1,"work",true);
        var scoped=directory.search("user","",0,"Service");
        assertEquals("lookup",scoped.at("/availableTools/0").asString());
        assertTrue(scoped.path("tools").isEmpty());
        var miss=directory.search("user","unknownref482",0,"Service");
        assertEquals(1,miss.path("grantedTools").asInt());
        assertEquals(scoped.path("availableTools"),miss.path("availableTools"));
        assertTrue(miss.path("tools").isEmpty());
        assertTrue(directory.search("user","lookup",0,"Service").at("/tools/0/id").isString());
        assertTrue(directory.search("user","lookup",0,"Serv").path("tools").isEmpty());
        grant(UUID.randomUUID(),1,"home",true);
        var choices=directory.search("user","lookup",0,"Service").path("tools");
        assertEquals(2,choices.size());
        assertFalse(choices.get(0).has("id"));
        assertFalse(choices.get(1).has("id"));
        grant(UUID.randomUUID(),1,"Service",false);
        assertTrue(directory.search("user","lookup",0,"Service").path("tools").isEmpty());
    }

    @Test void searchIncludesGrantedInputSourcesOutsideTheDirectMatches() {
        var id=UUID.randomUUID();
        var tools=json.createArrayNode();
        var allowed=json.createArrayNode();
        for (int i=0;i<12;i++) {
            allowed.add("report"+i);
            tools.addObject().put("name","report"+i).put("description","").put("readOnly",true)
                    .putObject("inputSchema").put("type","object").putArray("required").add("workspaceRef");
        }
        for (String name:List.of("resolve","private","mutate")) {
            if (!name.equals("private")) allowed.add(name);
            tools.addObject().put("name",name).put("description","List workspaceRef values")
                    .put("readOnly",!name.equals("mutate")).putObject("inputSchema").put("type","object");
        }
        rows.put(id,new Account(id,"user","App","team","https://example.org/mcp","NONE",null,null,
                "READY",1,tools.toString(),allowed.toString(),"[]",null,false,null,null));
        var directory=new ConnectorDirectory(connections,new AppCatalog(directoryHttp,json,""),json,false);
        var page=directory.search("user","report",0,"");
        assertEquals("resolve",page.at("/tools/1/name").asString());
        assertEquals(10,page.path("tools").size());
        assertEquals(3,directory.search("user","report",10,"").path("tools").size());
        assertTrue(directory.search("user","unrelated",0,"").path("tools").isEmpty());
    }

    @Test void missingAuthorizationShowsRecoveryInsteadOfOfferingTools() {
        var id=UUID.randomUUID();
        grant(id,1,"personal",true);
        var original=rows.get(id);
        rows.put(id,new Account(id,"user","Service","personal",original.endpoint(),"OAUTH","ref",null,
                "READY",1,original.tools(),original.allowed(),"[]",null,false,null,null));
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
        var directory=new ConnectorDirectory(service,new AppCatalog(directoryHttp,json,""),json,false);
        var hit=directory.search("user","Service",0,"").path("tools").path(0);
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
