package com.linkmind.finance.data.evidence;

import com.linkmind.Sha256;
import com.linkmind.conversation.result.*;
import com.linkmind.conversation.result.ResultProvider.*;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputFixture;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_DATABASE_TESTS",matches="1")
@EnabledIfEnvironmentVariable(named="LINKMIND_MEMORY_TEST_SCHEMA",matches="memory_test_[a-f0-9]{32}")
class EvidenceProjectionDatabaseTest extends PrivateInputFixture {
    private final ObjectMapper json=new ObjectMapper();

    @Override protected void configure(AnnotationConfigWebApplicationContext context) {
        context.register(SourceResults.class);
    }

    @Test void licensedCandidatesStayInTheAdmittedSessionAndCannotBecomeFacts() throws Exception {
        verify(false);
    }

    @Test void savedReviewReadsOnlyTheGrantedInputRevisionAndAllowsApprovedExport() throws Exception {
        verify(true);
    }

    private void verify(boolean saved) throws Exception {
        var rights=context.getBean(SourceRights.class);
        var views=context.getBean(SourceResults.class);
        var tx=context.getBean(TransactionTemplate.class);
        String xml=FilingImportTest.SOURCE+"<!--"+UUID.randomUUID()+"-->";
        UUID grant=UUID.randomUUID();
        var allow=Map.of(com.linkmind.finance.data.source.Access.OWNER_WEB,SourceRights.Decision.ALLOW);
        var uses=new EnumMap<Purpose,Map<String,SourceRights.Decision>>(Purpose.class);
        for (var use:List.of(Purpose.READ,Purpose.DISPLAY,Purpose.CALCULATE)) uses.put(use,allow);
        if (saved) for (var use:List.of(Purpose.RETAIN,Purpose.RETAIN_DIGEST,Purpose.RETAIN_RAW,
                Purpose.RETAIN_DERIVED,Purpose.RETAIN_IDENTIFIER,Purpose.REPLAY,Purpose.EXPORT)) uses.put(use,allow);
        var p=new SourceRights.Policy(Set.of("filing","sha256:"+Sha256.hex(xml)),uses,"test","synthetic",0L,
                null,0,0,0,-1,saved?600:0);
        Instant now=Instant.now();
        rights.db().insert(new RightsMapper.Grant(owner,grant,1,"licensed","LOCAL","US","filing","local","test",
                null,null,now.minusSeconds(10),now.plusSeconds(3600),json.writeValueAsString(p)));
        var data=json.writeValueAsString(Map.of("operationId",UUID.randomUUID(),"kind","filing","retention",saved?"saved":"memory",
                "purposes",saved?List.of("display","calculate","export"):List.of("display","calculate"),"data",Map.of("format","ixbrl","contentBase64",
                        Base64.getEncoder().encodeToString(xml.getBytes(StandardCharsets.UTF_8)))));
        UUID id=upload(data);
        confirm(id);
        var scope=bind(id);
        assertTrue(inputs.facts(scope).isEmpty());
        var receipt=new SourceResults.Receipt(Instant.now(),KnowledgeView.SYSTEM,now.plusSeconds(300),"核对","提取候选",
                Set.of(grant),List.of(),List.of(id),List.of(),new SourceResults.Page(0,1,"CustomSales","fact/0/"));
        var ref=new ResultRef(owner,conversation,UUID.randomUUID(),1,null);
        var reader=new ReaderContext("display",null,null,false);
        tx.executeWithoutResult(status->{ views.opening(ref,receipt).run(); status.setRollbackOnly(); });
        assertTrue(views.access(ref,reader).isEmpty());
        tx.executeWithoutResult(status->views.opening(ref,receipt).run());
        assertTrue(views.access(ref,reader).isPresent());
        if (!saved) assertTrue(views.access(ref,new ReaderContext("display",null,"other",false)).isEmpty());
        var export=new ReaderContext("export",null,null,false);
        assertEquals(saved,views.access(ref,export).isPresent());
        if (saved) assertEquals(1,views.project(ref,export,null).datasets().get("sources").rows().size());
        assertTrue(views.access(ref,new ReaderContext("display",UUID.randomUUID(),null,false)).isEmpty());
        assertTrue(views.access(new ResultRef(owner,UUID.randomUUID(),ref.resultId(),1,null),reader).isEmpty());
        var projection=views.project(ref,reader,null);
        assertEquals(1,projection.datasets().get("sources").rows().size());
        var row=projection.datasets().get("sources").rows().getFirst();
        assertEquals("1,234",row.cells().get("value"));
        assertEquals("e0",row.evidence().get("value"));
        assertTrue(row.cells().get("status").contains("待核对"));
        var detail=views.evidence(ref,new ReaderContext("evidence",null,null,false),"e0").orElseThrow();
        assertTrue(detail.text().contains("fact/0/context/c/unit/u"));
        assertTrue(detail.text().contains("1000"));
        assertEquals(0,count(id,"finance_fact","document_id"));
        send(first,"DELETE",path+"/"+id,"",200);
        assertTrue(views.access(ref,reader).isEmpty());
        assertTrue(rights.db().current(owner,grant).isPresent());
    }
}
