package com.linkmind.conversation.work;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkScopeController.Confirmation;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.research.Research;
import com.linkmind.finance.research.ResearchAccess;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ClassUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static com.linkmind.conversation.work.ObservationFixtures.IMPORT;

@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkObservationDatabaseTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REF = "a".repeat(64);
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private WorkMapper works;
    private ObservationMapper db;
    private String owner;
    private UUID chat;
    private UUID main;
    private WorkObservations observations;
    private LocalFeed feed;

    private static boolean researchInstalled() {
        return ClassUtils.isPresent("com.linkmind.finance.research.ResearchArchive",
                WorkObservationDatabaseTest.class.getClassLoader());
    }

    @BeforeAll void migrate() {
        var env = System.getenv();
        var schema = env.get("LINKMIND_MEMORY_TEST_SCHEMA");
        var data = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + env.get("LINKMIND_DB_PORT")
                + "/linkmind_demo?currentSchema=" + schema,
                env.getOrDefault("LINKMIND_DB_USER", System.getProperty("user.name")), env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
        context.registerBean(DataSource.class, () -> data);
        context.register(AccountAccess.class, ConversationSchema.class);
        context.scan("com.linkmind.persistence");
        if (researchInstalled()) {
            context.registerBean(ObjectMapper.class, () -> JSON);
            context.registerBean(TransactionTemplate.class, () -> new TransactionTemplate(new DataSourceTransactionManager(data)));
            context.register(SourceRights.class);
            var scanner = new ClassPathBeanDefinitionScanner(context, false);
            scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*[.]Research(Archive|Evidence)")));
            scanner.scan("com.linkmind.finance.research");
        }
        context.refresh();
        jdbc = new JdbcTemplate(data);
        tx = new TransactionTemplate(new DataSourceTransactionManager(data));
        works = context.getBean(WorkMapper.class);
        db = context.getBean(ObservationMapper.class);
    }

    @AfterAll void close() { context.close(); }

    @BeforeEach void fixture() {
        owner = UUID.randomUUID().toString();
        String name = owner.substring(0, 12);
        jdbc.update("INSERT INTO user_account(id,username,password_hash) VALUES(?::uuid,?,'fixture')", owner, name);
        var mapper = context.getBean(ConversationMapper.class);
        main=UUID.randomUUID();
        mapper.insertMainIfMissing(owner,main);
        chat=mapper.insertChat(owner,UUID.randomUUID()).id();
        jdbc.update("UPDATE conversation SET fixture_tools_version=8 WHERE id=?", chat);
        feed = new LocalFeed();
        observations = service();
    }

    private WorkObservations service() { return service(feed); }

    private WorkObservations service(ObservationSource source) {
        return new WorkObservations(context.getBean(AccountAccess.class), context.getBean(OriginMapper.class),
                new TurnJournal(context.getBean(ConversationMapper.class), JSON, null, null, 60),
                works, db, Optional.of(source), context.getBeanProvider(ResearchAccess.class).stream().findFirst(), JSON);
    }

    // Deterministic source pages. The account, generation, grants, Work checks, transactions and receipts are real.
    private class LocalFeed implements ObservationSource {
        private final AtomicInteger reads = new AtomicInteger();
        private List<Change> changes = List.of();
        private boolean complete = true;

        @Override public List<Authorized> catalog(String principal, UUID origin, String provider) {
            if (!owner.equals(principal) || !chat.equals(origin) || provider != null) return List.of();
            return List.of(new Authorized(new Target(REF, "合成字段", "CNY", "合成材料", null),
                    new UUID(1,2), 1, true, Set.of(new Grant(new UUID(1,2),1))));
        }

        @Override public boolean retained(String principal, UUID work) { return owner.equals(principal); }

        @Override public Page changes(String principal, UUID origin, Authorized selected, Instant after, Instant through) {
            assertEquals(owner,principal);
            assertEquals(chat,origin);
            assertEquals(REF,selected.target().targetRef());
            reads.incrementAndGet();
            return new Page(changes, complete);
        }
    }

    private Confirmation action() {
        var spec = new ObservationSpec(REF, ObservationSpec.Operator.CHANGE,null,1,ObservationSpec.Cadence.DAILY,
                "10:00","UTC",OffsetDateTime.now(ZoneOffset.UTC).plusDays(3),null,null);
        return new Confirmation(UUID.randomUUID(),"OBSERVE_PRIVATELY",null,null,JSON.valueToTree(spec));
    }

    private WorkObservations.Active confirm(Confirmation command) {
        return tx.execute(status -> observations.confirm(owner,chat,command));
    }

    private void due() {
        jdbc.update("""
                UPDATE finance_followup SET next_due=date_trunc('minute',now()),started_at='2025-12-01T00:00:00Z'
                WHERE owner_id=? AND ended_at IS NULL
                """,owner);
    }

    private void wake() { tx.executeWithoutResult(status -> observations.poll(owner)); }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE owner_id=?",Integer.class,owner);
    }

    @Test void scopeActionDoesNotInventMessagesAndEditingRevokesTheOldVersion() {
        assertEquals(1, observations.list(owner,chat).targets().size());
        assertEquals(0, count("work_scope_grant"));
        assertTrue(observations.targets(owner,chat,"test-model").isEmpty());
        var command = action();
        var first = confirm(command);
        assertEquals(first.workId(), confirm(command).workId());
        assertEquals(1,count("work_scope_grant"));
        assertEquals(0,jdbc.queryForObject("""
                SELECT count(*) FROM delegated_work WHERE owner_id=?
                AND (accepted_operation IS NOT NULL OR origin_message_id IS NOT NULL)
                """,Integer.class,owner));
        var work = works.find(first.workId()).orElseThrow();
        assertEquals(chat,work.originConversationId());
        assertEquals(8,work.originGrantVersion());
        assertEquals(1,work.grantVersion());
        assertTrue(work.observation());
        assertTrue(works.liveTurns(work.workerId()).isEmpty());
        assertTrue(db.active(owner,main).isEmpty());
        assertThrows(ResponseStatusException.class, () -> observations.list(UUID.randomUUID().toString(),chat));
        var changed = command.spec().deepCopy().asObject().put("time","12:30");
        assertThrows(WorkView.WorkRejection.class, () -> confirm(new Confirmation(command.operationId(),
                command.confirmation(),null,null,changed)));
        var edit = new Confirmation(UUID.randomUUID(),command.confirmation(),first.workId(),first.version(),changed);
        var second = confirm(edit);
        assertEquals(first.scopeGrantId(),second.scopeGrantId());
        assertEquals(2L,second.scopeGrantRev());
        assertTrue(works.find(first.workId()).orElseThrow().closed());
        assertFalse(works.authorized(first.workId(),first.version()));
        assertThrows(ResponseStatusException.class, () -> confirm(command));
        assertEquals(1,db.active(owner,chat).size());
        assertEquals(second.workId(),confirm(edit).workId());
    }

    @Test void pausedDeletedExpiredAndSwitchedGrantsNeverReadSourcePages() {
        var work = confirm(action());
        due();
        jdbc.update("""
                INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced,paused)
                VALUES(?,1,'','','','',true,true)
                """,owner);
        wake();
        assertTrue(db.due(owner).isEmpty());
        jdbc.update("UPDATE assistant_preferences SET paused=false,deleted=true WHERE owner_id=?",owner);
        wake();
        jdbc.update("UPDATE assistant_preferences SET deleted=false,generation=2 WHERE owner_id=?",owner);
        wake();
        jdbc.update("UPDATE assistant_preferences SET generation=1 WHERE owner_id=?",owner);
        jdbc.update("UPDATE conversation SET fixture_tools_version=9 WHERE id=?",chat);
        wake();
        jdbc.update("UPDATE conversation SET fixture_tools_version=8 WHERE id=?",chat);
        jdbc.update("UPDATE conversation SET fixture_tools_version=7 WHERE id=?",main);
        wake();
        jdbc.update("UPDATE conversation SET fixture_tools_version=1 WHERE id=?",main);
        jdbc.update("UPDATE finance_followup SET expires_at=now()-interval '1 day' WHERE owner_id=?",owner);
        wake();
        assertTrue(works.find(work.workId()).orElseThrow().closed());
        assertEquals(0,feed.reads.get());
    }

    @Test void simultaneousPollsRestartAndCorrectionsShareOnePrivateReceiptAcrossTwoWorks() throws Exception {
        confirm(action());
        confirm(action());
        due();
        var filing = new ObservationSource.Change("filing","1",false,ObservationSpecTest.fact(1,"3.20"));
        feed.changes = List.of(filing,filing,filing);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(this::wake);
            var second = pool.submit(this::wake);
            first.get();
            second.get();
        }
        assertEquals(1,feed.reads.get());
        assertEquals(2,count("finance_event"));
        assertEquals(1,count("finance_delivery"));
        assertEquals(2, jdbc.queryForObject("""
                SELECT count(*) FROM delegated_work_input i JOIN delegated_work w ON w.id=i.work_id
                WHERE w.owner_id=? AND i.turn_id IS NULL AND i.source='observation'
                  AND w.last_turn_id IS NULL
                  AND NOT EXISTS(SELECT FROM conversation_turn t WHERE t.conversation_id=w.worker_id)
                """,Integer.class,owner));
        observations=service();
        due();
        wake();
        assertEquals(1,count("finance_delivery"));
        jdbc.update("UPDATE finance_followup SET watermark=NULL WHERE owner_id=?",owner);
        feed.changes = List.of(filing,new ObservationSource.Change("filing","2",true,ObservationSpecTest.fact(1,"2.50")));
        due();
        wake();
        assertEquals(2,count("finance_delivery"));
        assertEquals(4,count("finance_event"));
        assertTrue(observations.list(owner,chat).active().stream().allMatch(w -> w.latest().contains("订正")));
        assertEquals(0,jdbc.queryForObject("""
                SELECT count(*) FROM delegated_work_message d JOIN delegated_work w ON w.id=d.work_id
                WHERE w.owner_id=? AND (d.text LIKE '%3.20%' OR d.text LIKE '%2.50%')
                """,Integer.class,owner));
    }

    @Test void incompletePagesHaveNoWatermarkAndStopCannotResurrectThem() {
        var work = confirm(action());
        feed.complete = false;
        due();
        wake();
        var watch = db.watch(owner,work.workId()).orElseThrow();
        assertNull(watch.watermark());
        assertTrue(watch.gap());
        assertEquals(1,count("finance_delivery"));
        due();
        wake();
        assertEquals(1,count("finance_delivery"));
        tx.executeWithoutResult(status -> works.retire(owner,chat));
        due();
        wake();
        assertEquals(2,feed.reads.get());
        assertTrue(db.watch(owner,work.workId()).isEmpty());
    }

    private Fact record(EvidenceStore store, int day, String value, Set<Purpose> permissions) {
        var expiry = Instant.now().plus(Duration.ofDays(8)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var id = UUID.randomUUID();
        var grant = store.rights().ownedInput(owner,id,1,"filing","fixture",Set.of("earnings"),permissions,expiry);
        var now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        var time = new InformationTime(null,null,"UTC",null,now,now,true,now);
        var node = JSON.valueToTree(ObservationSpecTest.fact(day,value)).asObject();
        node.set("time", JSON.valueToTree(time));
        node.set("ref", JSON.valueToTree(new FactRef(id,1,"earnings","1")));
        node.put("rightsRef",grant.toString()).put("expiresAt",expiry.toString());
        node.get("evidence").asObject().put("sourceFamily","owner").put("externalDocId",id.toString());
        var fact = JSON.treeToValue(node,Fact.class);
        assertTrue(store.record(owner,List.of(fact)));
        return fact;
    }

    @Test void onlyIndividuallyLicensedImportsEnterTheSelectedFieldAndRevocationHidesItImmediately() {
        var rights = new SourceRights(context.getBean(RightsMapper.class), JSON);
        var store = new EvidenceStore(context.getBean(EvidenceMapper.class),rights,JSON,tx);
        observations = service(new ObservationEvidence(context.getBean(ObservationEvidenceMapper.class),JSON));
        var unlicensed = EnumSet.copyOf(IMPORT);
        unlicensed.remove(Purpose.OBSERVE);
        record(store,1,"100",unlicensed);
        assertTrue(observations.list(owner,chat).targets().isEmpty());
        record(store,2,"200",IMPORT);
        var target = observations.list(owner,chat).targets().getFirst();
        assertTrue(target.coverage().contains("导入"));
        assertTrue(observations.targets(owner,chat,"example/model").isEmpty());
        var command = action();
        command.spec().asObject().put("targetRef",target.targetRef());
        var first = confirm(command);
        record(store,3,"300",unlicensed);
        jdbc.update("UPDATE finance_followup SET next_due=now() WHERE owner_id=?",owner);
        wake();
        assertEquals(0,count("finance_event"));
        var received = record(store,4,"400",IMPORT);
        jdbc.update("UPDATE finance_followup SET next_due=now() WHERE owner_id=?",owner);
        wake();
        assertEquals(1,count("finance_event"));
        assertEquals(1,count("finance_delivery"));
        var active = observations.list(owner,chat).active().getFirst();
        assertEquals(first.workId(),active.workId());
        assertTrue(active.latest().contains("变化"));
        assertFalse(active.latest().contains("400"));
        assertTrue(rights.revoke(owner,received.rightsRef(),received.rightsVersion()));
        assertTrue(observations.list(owner,chat).active().isEmpty());
        jdbc.update("UPDATE finance_followup SET next_due=now() WHERE owner_id=?",owner);
        wake();
        assertTrue(works.find(first.workId()).orElseThrow().closed());
    }

    // Seed the archive through its persisted format. Only ResearchAccess can decide if a revision is usable.
    private UUID savedResearch(Fact basis) {
        var id = UUID.randomUUID();
        tx.executeWithoutResult(status -> {
            jdbc.update("""
                    INSERT INTO finance_research(owner_id,id,conversation_id,subject,head_rev,saved_rev,
                        assistant_generation,origin_grant_version) VALUES(?,?,?,'合成研究',2,2,1,8)
                    """,owner,id,chat);
            var claim = UUID.randomUUID();
            for (int rev = 1; rev <= 2; rev++) {
                var support = rev == 1 ? "," + JSON.writeValueAsString(Map.of("role","support","fact",basis.ref())) : "";
                var claims = """
                        [{"id":"%s","kind":"hypothesis","text":"受限结论","author":"assistant","state":"untested",
                          "alternatives":["回款周期不同"],"invalidation":"账龄未变",
                          "evidence":[{"role":"gap","gap":"需核对账龄"}%s]}]
                        """.formatted(claim,support);
                jdbc.update("""
                        INSERT INTO finance_revision(owner_id,research_id,revision,parent,operation_id,message_id,
                            message_revision,author,as_of,knowledge_view,method,method_version,model_provider,model_name,
                            change_note,claims,changed_claim_ids)
                        VALUES(?,?,?,?,?,?,?,'assistant',now(),'system','cash',1,'fixture','snapshot','合成变更',?::jsonb,
                            jsonb_build_array(?::uuid))
                        """,owner,id,rev,rev==1 ? null : 1,UUID.randomUUID(),UUID.randomUUID(),REF,claims,claim);
                jdbc.update("""
                        INSERT INTO finance_evidence(owner_id,research_id,revision,claim_id,evidence_id,role)
                        VALUES(?,?,?,?,0,'gap')
                        """,owner,id,rev,claim);
            }
            var ref = basis.ref();
            jdbc.update("""
                    INSERT INTO finance_evidence(owner_id,research_id,revision,claim_id,evidence_id,role,
                        document_id,document_rev,fact_key,mapping_version,rights_ref,rights_version)
                    VALUES(?,?,1,?,1,'support',?,?,?,?,?,?)
                    """,owner,id,claim,ref.documentId(),ref.rev(),ref.factKey(),ref.mappingVersion(),
                    basis.rightsRef(),basis.rightsVersion());
        });
        return id;
    }

    private void assertPublicationLock(String sql, UUID id) {
        // This independent connection must not be able to change a dependency while the
        // private receipt is still uncommitted. NOWAIT also makes a missing lock deterministic.
        var blocked = assertThrows(java.sql.SQLException.class,()-> {
            try (var connection=jdbc.getDataSource().getConnection(); var statement=connection.prepareStatement(sql)) {
                statement.setString(1,owner);
                statement.setObject(2,id);
                statement.executeQuery();
            }
        });
        assertEquals("55P03",blocked.getSQLState());
    }

    @EnabledIf("researchInstalled")
    @ParameterizedTest
    @ValueSource(strings={"deleteResearch","deleteChat","revokeEvidence"})
    void aPinnedSavedEditionStopsWhenItsArchiveOriginOrHistoricalEvidenceIsWithdrawn(String withdrawal) {
        var rights = context.getBean(SourceRights.class);
        var store = new EvidenceStore(context.getBean(EvidenceMapper.class),rights,JSON,tx);
        observations = service(new ObservationEvidence(context.getBean(ObservationEvidenceMapper.class),JSON));
        record(store,1,"100",IMPORT);
        var target = observations.list(owner,chat).targets().getFirst();
        var basis = ObservationFixtures.publish(store,owner);
        var access = context.getBean(ResearchAccess.class);
        var revision = new Research.Rev(savedResearch(basis),1);
        assertTrue(access.active(owner,chat,revision));
        assertFalse(access.active(owner,main,revision));
        var command = action();
        command.spec().asObject().put("targetRef",target.targetRef())
                .put("researchId",revision.researchId().toString()).put("rev",revision.rev());
        var work = confirm(command);
        record(store,2,"200",IMPORT);
        jdbc.update("UPDATE finance_followup SET next_due=now() WHERE owner_id=?",owner);
        tx.executeWithoutResult(status -> {
            observations.poll(owner);
            assertPublicationLock("SELECT id FROM finance_research WHERE owner_id=? AND id=? FOR UPDATE NOWAIT",revision.researchId());
            assertPublicationLock("SELECT id FROM finance_rights WHERE owner_id=? AND id=? FOR UPDATE NOWAIT",basis.rightsRef());
            assertPublicationLock("SELECT id FROM finance_document WHERE owner_id=? AND id=? FOR KEY SHARE NOWAIT",basis.ref().documentId());
        });
        assertEquals(1,count("finance_delivery"));
        assertEquals(1,observations.list(owner,chat).active().getFirst().spec().rev());
        assertEquals(0,jdbc.queryForObject("""
                SELECT count(*) FROM delegated_work_message WHERE work_id=? AND text LIKE '%受限结论%'
                """,Integer.class,work.workId()));
        if ("revokeEvidence".equals(withdrawal)) {
            assertTrue(rights.revoke(owner,basis.rightsRef(),basis.rightsVersion()));
            assertFalse(access.active(owner,chat,revision));
            assertTrue(access.active(owner,chat,new Research.Rev(revision.researchId(),2)));
            assertEquals(target.targetRef(),observations.list(owner,chat).targets().getFirst().targetRef());
            assertTrue(observations.list(owner,chat).active().isEmpty());
        } else if ("deleteResearch".equals(withdrawal)) {
            assertEquals(1,jdbc.update("DELETE FROM finance_research WHERE owner_id=? AND id=?",owner,revision.researchId()));
            assertFalse(access.active(owner,chat,revision));
            assertTrue(observations.list(owner,chat).active().isEmpty());
        } else {
            tx.executeWithoutResult(status -> {
                works.retire(owner,chat);
                jdbc.update("UPDATE conversation SET deleted_at=now() WHERE id=?",chat);
            });
            assertFalse(works.authorized(work.workId(),works.find(work.workId()).orElseThrow().version()));
            assertThrows(ResponseStatusException.class, () -> observations.list(owner,chat));
        }
        record(store,3,"300",IMPORT);
        jdbc.update("UPDATE finance_followup SET next_due=now() WHERE owner_id=?",owner);
        wake();
        assertEquals(1,count("finance_delivery"));
        assertEquals(1,count("finance_event"));
        assertTrue(works.find(work.workId()).orElseThrow().closed());
    }

    @Test void oneReviewedModelMayDiscoverTheFieldButNotItsValuesOrAnotherConversationsTarget() {
        var rights = new SourceRights(context.getBean(RightsMapper.class), JSON);
        var store = new EvidenceStore(context.getBean(EvidenceMapper.class),rights,JSON,tx);
        observations = service(new ObservationEvidence(context.getBean(ObservationEvidenceMapper.class),JSON));
        ObservationFixtures.publish(store, owner);
        var found = observations.targets(owner,chat,"fixture/fixture");
        assertEquals(1,found.size());
        assertTrue(observations.targets(owner,chat,"fixture/other").isEmpty());
        var spec = ObservationFixtures.spec(found.getFirst().targetRef());
        assertTrue(observations.available(owner,chat,spec,"fixture/fixture"));
        assertFalse(observations.available(owner,main,spec,"fixture/fixture"));
        assertFalse(observations.available(owner,chat,spec,"fixture/other"));
        spec.asObject().put("researchId",UUID.randomUUID().toString()).put("rev",1);
        assertFalse(observations.available(owner,chat,spec,"fixture/fixture"));
        assertEquals(0,count("finance_followup"));
    }

    @Test void resumingAfterAStaleSlotStartsAFutureWindowAndRechecksEvidence() {
        var work=confirm(action());
        var item=works.find(work.workId()).orElseThrow();
        works.pause(item.id(),item.lastTurnId());
        due();
        wake();
        assertEquals(0,feed.reads.get());
        tx.executeWithoutResult(status -> {
            observations.resume(owner,item.id());
            works.transition(item.id(),"WAITING",null,null,item.lastTurnId());
        });
        wake();
        assertEquals(0,feed.reads.get());
        assertTrue(db.watch(owner,item.id()).orElseThrow().due().isAfter(OffsetDateTime.now()));
        assertTrue(works.liveTurns(item.workerId()).isEmpty());
        works.pause(item.id(),item.lastTurnId());
        jdbc.update("UPDATE work_scope_grant SET revoked_at=now() WHERE owner_id=?",owner);
        assertThrows(ResponseStatusException.class,() -> observations.resume(owner,item.id()));
    }
}
