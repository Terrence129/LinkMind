package com.linkmind.finance.input;

import com.linkmind.account.AccountAccess;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.data.source.SourceRights;
import com.linkmind.finance.data.evidence.FilingImport;
import com.linkmind.finance.data.evidence.EvidenceStore;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.Profile;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;

import static com.linkmind.finance.input.PrivateImport.JSON;
import static com.linkmind.finance.input.PrivateImportTest.UPLOAD;
import static org.junit.jupiter.api.Assertions.*;

/** Only the protocol slice is started. Real servlet login, origin checks, Flyway, PostgreSQL and source rights. */
public abstract class PrivateInputFixture {
    protected static final String ORIGIN="http://127.0.0.1:5173";
    protected final String namespace="memory_test_"+UUID.randomUUID().toString().replace("-","");
    protected final String credentials=JSON.writeValueAsString(Map.of("username","synthetic","password",UUID.randomUUID().toString()));
    protected final UUID conversation=UUID.randomUUID();
    protected final String path="/api/conversations/"+conversation+"/private-inputs";
    @TempDir static Path root;
    protected Tomcat server;
    protected AnnotationConfigWebApplicationContext context;
    protected JdbcTemplate sql;
    protected String host;
    protected String owner;
    protected PrivateInputs inputs;
    protected boolean created;
    protected final HttpClient first=client();
    protected final HttpClient second=client();
    protected final HttpClient stranger=client();

    @EnableWebMvc
    @EnableTransactionManagement
    static class Web {
        @Bean TransactionTemplate tx(PlatformTransactionManager manager) { return new TransactionTemplate(manager); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
        @Bean DataSource dataSource(org.springframework.core.env.Environment env) {
            return connection(env.getRequiredProperty("test.schema"));
        }
        @Bean PlatformTransactionManager transactionManager(DataSource source) {
            return new DataSourceTransactionManager(source);
        }
    }

    // Exercise the same transaction contract as SessionService while the other work packages build independently.
    @Profile("private-input-fixture")
    @RestController
    static class Bind {
        protected final AccountAccess accounts;
        protected final PrivateInputs inputs;
        Bind(AccountAccess accounts, PrivateInputs inputs) { this.accounts=accounts; this.inputs=inputs; }
        @PostMapping("/api/test/{conversation}/{message}")
        @Transactional
        public void bind(HttpServletRequest request,@PathVariable UUID conversation,@PathVariable UUID message,
                         @RequestBody List<UUID> refs) {
            inputs.bind(accounts.requireWorkspace(request),conversation,message,refs);
            if ("rollback".equals(request.getQueryString()))
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
    }

    protected static DataSource connection(String namespace) {
        var env=System.getenv();
        return new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+env.get("LINKMIND_DB_PORT")
                +"/linkmind_demo?currentSchema="+namespace,env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),
                env.getOrDefault("LINKMIND_DB_PASSWORD",""));
    }

    protected static HttpClient client() {
        return HttpClient.newBuilder().proxy(ProxySelector.of(null)).cookieHandler(new CookieManager()).build();
    }

    protected void configure(AnnotationConfigWebApplicationContext context) throws Exception {}

    protected void beforeMigration() throws Exception {}

    @BeforeAll protected void start() throws Exception {
        sql=new JdbcTemplate(connection(namespace));
        sql.execute("CREATE SCHEMA "+namespace);
        created=true;
        context=new AnnotationConfigWebApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("private-test",
                Map.of("test.schema",namespace,"linkmind.web.origin",ORIGIN)));
        context.getEnvironment().setActiveProfiles("private-input-fixture");
        context.scan("com.linkmind.persistence");
        context.register(Web.class,Bind.class,AccountAccess.class,ConversationSchema.class,SourceRights.class,
                EvidenceStore.class,FilingImport.class,PrivateFilings.class,PrivateInputs.class,PrivateInputController.class);
        for (var name:List.of("AccountController","AccountLimits","AccountWebConfiguration","Passwords"))
            context.register(Class.forName("com.linkmind.account."+name));
        configure(context);
        server=new Tomcat();
        server.setBaseDir(root.toString());
        server.setPort(0);
        server.getConnector().setProperty("address","127.0.0.1");
        var app=server.addContext("",root.toString());
        var filter=new FilterDef();
        filter.setFilterName("json");
        filter.setFilter(new PrivateInputController.BodyGuard());
        app.addFilterDef(filter);
        var mapping=new FilterMap();
        mapping.setFilterName("json");
        mapping.addURLPattern("/*");
        app.addFilterMap(mapping);
        Tomcat.addServlet(app,"dispatcher",new DispatcherServlet(context)).setLoadOnStartup(1);
        app.addServletMappingDecoded("/","dispatcher");
        server.start();
        inputs=context.getBean(PrivateInputs.class);
        host="http://127.0.0.1:"+server.getConnector().getLocalPort();
        beforeMigration();
        context.getBean(ConversationSchema.class).ensureReady();
        owner=JSON.readTree(send(first,"POST","/api/session/register",credentials,201)).get("owner").asString();
        send(second,"POST","/api/session",credentials,200);
        send(stranger,"POST","/api/session/register",credentials.replace("synthetic","stranger"),201);
        sql.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','fixture')",conversation,owner);
    }

    @AfterAll protected void stop() throws Exception {
        try {
            for (var client:List.of(first,second,stranger)) client.close();
            if (server!=null) { server.stop(); server.destroy(); }
        } finally {
            if (created) sql.execute("DROP SCHEMA "+namespace+" CASCADE");
        }
    }

    protected String send(HttpClient client,String method,String target,String body,int expected) throws Exception {
        var result=client.send(HttpRequest.newBuilder(URI.create(host+target)).header("Origin",ORIGIN)
                .header("Content-Type","application/json").method(method,HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(expected,result.statusCode(),target);
        assertFalse(result.body().contains("probe-secret"));
        return result.body();
    }

    protected String upload(boolean saved) {
        return UPLOAD.replace("memory",saved ? "saved":"memory")
                .replace("00000000-0000-0000-0000-000000000001",UUID.randomUUID().toString());
    }

    protected UUID upload(String data) throws Exception {
        String body=send(first,"POST",path,data,200);
        assertFalse(body.contains("10.000000001"));
        return UUID.fromString(JSON.readTree(body).get("privateInputRef").asString());
    }

    protected String confirm(UUID ref) throws Exception {
        String body=JSON.writeValueAsString(new PrivateInput.Confirm(UUID.randomUUID(),1));
        var target=path+"/"+ref+"/confirm";
        var result=send(first,"POST",target,body,200);
        assertEquals("confirmed",JSON.readTree(result).get("state").asString());
        assertEquals(result,send(first,"POST",target,body,200));
        send(first,"POST",target,body.replace("\"expectedRev\":1","\"expectedRev\":2"),409);
        return body;
    }

    protected AgentTool.Scope bind(UUID id) throws Exception {
        UUID turn=UUID.randomUUID(),message=UUID.randomUUID();
        Long seq=sql.queryForObject("UPDATE conversation SET last_sequence=last_sequence+1 WHERE id=? RETURNING last_sequence",
                Long.class,conversation);
        sql.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state)
                VALUES(?,?,'CHAT',?,'fixture','snapshot','{}','QUEUED')
                """,turn,conversation,seq);
        sql.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text)
                VALUES(?,?,?,?,'user',?,'synthetic')
                """,message,conversation,turn,seq,UUID.randomUUID());
        sql.update("""
                INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation)
                SELECT ?,conversation_id,id,encode(sha256(convert_to(text,'UTF8')),'hex'),1
                  FROM conversation_message WHERE id=? ON CONFLICT DO NOTHING
                """,owner,message);
        String target="/api/test/"+conversation+"/"+message;
        send(first,"POST",target,JSON.writeValueAsString(List.of(id,UUID.randomUUID())),404);
        assertEquals(0,sql.queryForObject("SELECT count(*) FROM finance_private_binding WHERE message_id=?",Integer.class,message));
        send(first,"POST",target,JSON.writeValueAsString(List.of(id)),200);
        sql.update("UPDATE conversation_turn SET state='RUNNING' WHERE id=?",turn);
        return new AgentTool.Scope(new Turn(turn,conversation,owner,null,null,null),"CHAT",1,false,true,false);
    }

    @AfterEach protected void end() {
        sql.update("UPDATE conversation_turn SET state='COMPLETED' WHERE state='RUNNING'");
    }

    protected int count(UUID ref,String table,String key) {
        return sql.queryForObject("SELECT count(*) FROM "+table+" WHERE "+key+"=?",Integer.class,ref);
    }
}
