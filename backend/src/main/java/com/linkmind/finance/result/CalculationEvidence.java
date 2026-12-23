package com.linkmind.finance.result;

import com.linkmind.finance.data.evidence.EvidenceMapper;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.KnowledgeView;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;

/** Bounded public-document lookups. Private imports can only be read through the original Web input.
 * Apply E's knowledge clock, withdrawal filter and exact source version on every result read. */
@Mapper
interface CalculationEvidence {
    @Select(EvidenceMapper.READ + EvidenceMapper.VISIBLE + EvidenceMapper.NOT_WITHDRAWN + """
            AND (f.document_id,f.revision,f.fact_key,f.mapping_version) IN (
                SELECT "documentId",rev,"factKey","mappingVersion" FROM jsonb_to_recordset(#{refs}::jsonb)
                    AS keys("documentId" uuid, rev integer, "factKey" text, "mappingVersion" text))
            AND NOT (d.information_time->>'privateImport')::boolean AND p.protocol IN ('MCP','REST')
            AND p.rights_version=d.rights_version AND p.policy_version=d.policy_version
            AND p.policy#>>'{permissions,READ,OWNER_WEB}'='ALLOW'
            AND p.policy#>>'{permissions,CALCULATE,OWNER_WEB}'='ALLOW'
            AND p.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
            AND p.policy#>>'{permissions,REPLAY,OWNER_WEB}'='ALLOW'
            AND p.policy#>>'{permissions,RETAIN_IDENTIFIER,OWNER_WEB}'='ALLOW'
            AND p.policy#>>'{permissions,RETAIN_DERIVED,OWNER_WEB}'='ALLOW'
            ORDER BY f.document_id,f.revision,f.fact_key,f.mapping_version
            """)
    List<String> rows(String owner,String refs,Instant asOf,String view,String purpose,String destination);

    // A withdrawal event references this row. Hold it through V's approval transaction so the event
    // either precedes the final fact read or follows the decision, including for multi-document results.
    @Select("""
            SELECT d.id FROM finance_document d
            WHERE d.owner_id=#{owner} AND (d.id,d.revision) IN (
              SELECT "documentId",rev FROM jsonb_to_recordset(#{refs}::jsonb) AS keys("documentId" uuid,rev integer))
            ORDER BY d.id,d.revision FOR UPDATE
            """)
    List<UUID> lockDocuments(String owner,String refs);

    default List<Fact> resolve(ObjectMapper json,String owner,Collection<FactRef> refs,Instant asOf,Purpose purpose) {
        return resolve(json,owner,refs,asOf,purpose,OWNER_WEB);
    }

    default List<Fact> resolve(ObjectMapper json,String owner,Collection<FactRef> refs,Instant asOf,
                               Purpose purpose,String destination) {
        if (refs.isEmpty()) return List.of();
        if (refs.size()>128) throw new IllegalArgumentException("evidence_limit");
        var facts=rows(owner,json.writeValueAsString(refs),asOf,KnowledgeView.SYSTEM.wire(),purpose.name(),destination)
                .stream().map(row->json.readValue(row,Fact.class)).toList();
        if (facts.size()!=refs.size()) throw new IllegalArgumentException("unavailable_source");
        for (var f:facts) {
            var p=f.period();
            if (!refs.contains(f.ref()) || f.time().privateImport() || !f.time().visible(asOf,KnowledgeView.SYSTEM)
                    || p.observedAt()!=null && p.observedAt().isAfter(asOf)
                    || p.effectiveAt()!=null && p.effectiveAt().isAfter(asOf))
                throw new IllegalArgumentException("unavailable_source");
        }
        return facts;
    }
}
