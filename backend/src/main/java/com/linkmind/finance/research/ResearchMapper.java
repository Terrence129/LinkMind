package com.linkmind.finance.research;

import com.linkmind.conversation.assistant.Origin;
import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.EvidenceMapper;
import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
interface ResearchMapper {
    record Head(UUID id, UUID conversation, String subject, int headRev, Integer savedRev, Instant draftUntil) {
        boolean saved() { return Integer.valueOf(headRev).equals(savedRev); }
        @Override public String toString() { return "Head[" + headRev + "]"; }
    }

    record Edition(UUID researchId, int rev, UUID messageId, String messageRevision, String author,
                   Instant asOf, String view, String method, int methodVersion, String provider, String model,
                   String change, String claims, String changed, Instant capturedAt) {
        @Override public String toString() { return "Edition[" + rev + "]"; }
    }

    record Leaf(UUID claimId, int index, String role, FactRef fact, UUID rights, Long rightsVersion,
                UUID inputClaim, String nodeId) {}

    String VISIBLE = """
            SELECT h.id,h.conversation_id,h.subject,h.head_rev,h.saved_rev,h.draft_until
              FROM finance_research h LEFT JOIN assistant_preferences p ON p.owner_id=h.owner_id
             WHERE h.owner_id=#{owner}
               AND (h.saved_rev=h.head_rev OR (h.draft_until>clock_timestamp()
                    AND h.assistant_generation=coalesce(p.generation,1)
                    AND EXISTS (SELECT FROM conversation_available c WHERE c.id=h.conversation_id
                                 AND c.owner_id=h.owner_id AND c.fixture_tools_allowed AND c.fixture_tools_version=h.origin_grant_version)))
            """;

    @Select(VISIBLE + " AND h.id=#{id}")
    Optional<Head> head(String owner, UUID id);

    @Select(VISIBLE + """
            AND h.conversation_id=#{conversation} AND strpos(lower(h.subject),lower(#{query}))>0
            ORDER BY h.updated_at DESC,h.id LIMIT 11 OFFSET #{offset}
            """)
    List<Head> candidates(String owner, UUID conversation, String query, int offset);

    String EDITION = """
            SELECT research_id, revision, message_id, message_revision, author, as_of, knowledge_view,
                method, method_version, model_provider, model_name, change_note, claims::text,
                changed_claim_ids::text, captured_at FROM finance_revision
            WHERE owner_id=#{owner}
            """;

    @Select(EDITION + """
            AND research_id=#{id} AND (#{rev}::integer IS NULL OR revision=#{rev})
            AND (#{asOf}::timestamptz IS NULL OR captured_at<=#{asOf})
            ORDER BY revision DESC LIMIT 1
            """)
    Optional<Edition> edition(String owner, UUID id, Integer rev, Instant asOf);

    @Select(EDITION + " AND operation_id=#{operation}")
    Optional<Edition> written(String owner, UUID operation);

    @Select("""
            SELECT DISTINCT value::uuid AS value FROM finance_revision r
            CROSS JOIN LATERAL jsonb_array_elements_text(r.changed_claim_ids)
            WHERE r.owner_id=#{owner} AND research_id=#{id} AND revision>#{after}
            ORDER BY value LIMIT 64
            """)
    List<UUID> differences(String owner, UUID id, int after);

    @Select("""
            SELECT m.text FROM conversation_message m
            JOIN conversation_available c ON c.id=m.conversation_id AND c.owner_id=#{owner}
            JOIN conversation_web_input w ON w.message_id=m.id AND w.owner_id=c.owner_id AND w.conversation_id=c.id
            WHERE m.id=#{message} AND m.role='user' AND w.revision=#{revision}
              AND encode(sha256(convert_to(m.text,'UTF8')),'hex')=w.revision
            """)
    Optional<String> original(String owner, UUID message, String revision);

    @Insert("""
            INSERT INTO finance_research(owner_id,id,conversation_id,subject,head_rev,assistant_generation,origin_grant_version,draft_until)
            VALUES(#{origin.owner},#{id},#{origin.conversationId},#{subject},1,#{origin.assistantGeneration},#{origin.originGrantVersion},#{until})
            """)
    void create(Origin origin, UUID id, String subject, Instant until);

    @Update("""
            UPDATE finance_research SET head_rev=head_rev+1,updated_at=clock_timestamp(),
                draft_until=CASE WHEN saved_rev IS NULL THEN draft_until ELSE NULL END,
                saved_rev=CASE WHEN saved_rev IS NULL THEN NULL ELSE head_rev+1 END
            WHERE owner_id=#{origin.owner} AND id=#{id} AND conversation_id=#{origin.conversationId}
              AND head_rev=#{expected} AND (saved_rev=head_rev OR
                   (assistant_generation=#{origin.assistantGeneration} AND draft_until>clock_timestamp()))
            """)
    int advance(Origin origin, UUID id, int expected);

    @Insert("""
            INSERT INTO finance_revision(owner_id,research_id,revision,parent,operation_id,message_id,
                message_revision,author,as_of,knowledge_view,method,method_version,model_provider,model_name,
                change_note,claims,changed_claim_ids)
            VALUES(#{origin.owner},#{r.researchId},#{r.rev},nullif(#{r.rev}-1,0),#{origin.operationId},
                #{origin.messageId},#{origin.messageRevision},#{r.author},#{r.asOf},#{r.view},#{r.method},
                #{r.methodVersion},#{r.provider},#{r.model},#{r.change},#{r.claims}::jsonb,#{r.changed}::jsonb)
            """)
    void append(Origin origin, Edition r);

    @Insert("""
            <script>
            INSERT INTO finance_evidence(owner_id,research_id,revision,claim_id,evidence_id,role,document_id,
                document_rev,fact_key,mapping_version,rights_ref,rights_version,input_claim,node_id) VALUES
            <foreach collection="leaves" item="leaf" separator=",">
                (#{owner},#{version.researchId},#{version.rev},#{leaf.claimId},#{leaf.index},#{leaf.role},
                 #{leaf.fact.documentId},#{leaf.fact.rev},#{leaf.fact.factKey},#{leaf.fact.mappingVersion},
                 #{leaf.rights},#{leaf.rightsVersion},#{leaf.inputClaim},#{leaf.nodeId})
            </foreach>
            </script>
            """)
    void index(String owner, Research.Rev version, List<Leaf> leaves);

    // Use E's exact version, knowledge-time and present-withdrawal criteria for a bounded batch.
    @Select(EvidenceMapper.READ + EvidenceMapper.VISIBLE + EvidenceMapper.NOT_WITHDRAWN + """
            AND (f.document_id,f.revision,f.fact_key,f.mapping_version) IN (
                SELECT "documentId",rev,"factKey","mappingVersion" FROM jsonb_to_recordset(#{refs}::jsonb)
                AS keys("documentId" uuid, rev integer, "factKey" text, "mappingVersion" text))
            AND p.rights_version=d.rights_version AND p.policy_version=d.policy_version
            AND p.policy->'permissions'->'READ'->>'OWNER_WEB'='ALLOW'
            AND p.policy->'permissions'->'REPLAY'->>'OWNER_WEB'='ALLOW'
            AND p.policy->'permissions'->'RETAIN'->>'OWNER_WEB'='ALLOW'
            AND p.policy->'permissions'->'RETAIN_IDENTIFIER'->>'OWNER_WEB'='ALLOW'
            AND p.policy->'permissions'->'RETAIN_DERIVED'->>'OWNER_WEB'='ALLOW'
            AND (NOT (d.information_time->>'privateImport')::boolean OR EXISTS (
                SELECT FROM finance_private_input i JOIN conversation_available c
                  ON c.id=i.conversation_id AND c.owner_id=i.owner_id AND c.fixture_tools_allowed
                  AND c.fixture_tools_version=i.grant_version
                WHERE i.owner_id=#{owner} AND i.id=d.id AND i.rights_ref=p.id AND i.rights_version=p.rights_version
                  AND i.kind='filing' AND i.revoked_at IS NULL AND i.expires_at>statement_timestamp()
                  AND (#{purpose}<>'EXPORT' OR i.allow_export)))
            AND (#{message}::uuid IS NULL OR NOT (d.information_time->>'privateImport')::boolean
                OR jsonb_exists(#{selected}::jsonb,d.id::text)
                OR EXISTS (SELECT FROM finance_private_binding b JOIN finance_private_input i
                    ON (i.owner_id,i.id,i.revision)=(b.owner_id,b.input_id,b.revision)
                    JOIN conversation_web_input web ON web.message_id=b.message_id AND web.owner_id=b.owner_id
                    WHERE b.owner_id=#{owner} AND b.message_id=#{message} AND b.message_revision=web.revision
                      AND i.id=d.id AND i.rights_ref=p.id AND i.rights_version=p.rights_version
                      AND i.revoked_at IS NULL AND i.expires_at>statement_timestamp())
                OR EXISTS (SELECT FROM finance_evidence e WHERE e.owner_id=#{owner}
                    AND e.research_id=#{previous} AND e.revision=#{previousRev}
                    AND (e.document_id,e.document_rev,e.fact_key,e.mapping_version)=
                        (f.document_id,f.revision,f.fact_key,f.mapping_version)))
            """)
    List<String> facts(String owner, String refs, Instant asOf, String view, String purpose, String destination,
                       UUID message, String selected, UUID previous, int previousRev);

    @Select("""
            SELECT DISTINCT e.claim_id FROM finance_evidence e
            LEFT JOIN finance_current_rights r ON r.owner_id=e.owner_id AND r.id=e.rights_ref
              AND r.rights_version=e.rights_version
            WHERE e.owner_id=#{owner} AND e.research_id=#{version.researchId} AND e.revision=#{version.rev}
              AND e.rights_ref IS NOT NULL AND r.id IS NULL
            """)
    Set<UUID> withdrawn(String owner, Research.Rev version);

    @Select("""
            SELECT r.id FROM finance_rights r
            WHERE r.owner_id=#{owner} AND EXISTS (
               SELECT FROM finance_evidence e WHERE e.owner_id=r.owner_id AND e.rights_ref=r.id
                 AND e.research_id=#{r.researchId} AND e.revision=#{r.rev})
            ORDER BY r.id FOR SHARE
            """)
    List<UUID> lockGrants(String owner, Research.Rev r);

    @Select("""
            SELECT id FROM finance_research WHERE owner_id=#{owner} AND id=#{r.researchId}
              AND head_rev=#{r.rev} AND saved_rev=head_rev FOR SHARE
            """)
    Optional<UUID> lockSaved(String owner, Research.Rev r);

    // A withdrawal event references the exact document via FK. Hold through the notice transaction.
    @Select("""
            SELECT d.id FROM finance_document d WHERE d.owner_id=#{owner} AND EXISTS (
               SELECT FROM finance_evidence e WHERE e.owner_id=d.owner_id
                 AND e.document_id=d.id AND e.document_rev=d.revision
                 AND e.research_id=#{r.researchId} AND e.revision=#{r.rev})
            ORDER BY d.id,d.revision FOR UPDATE
            """)
    List<UUID> lockDocuments(String owner, Research.Rev r);

    @Update("""
            UPDATE finance_research SET saved_rev=head_rev,draft_until=NULL,updated_at=clock_timestamp()
            WHERE owner_id=#{owner} AND id=#{r.researchId} AND conversation_id=#{conversation} AND head_rev=#{r.rev}
              AND assistant_generation=#{generation} AND draft_until>clock_timestamp() AND saved_rev IS NULL
            """)
    int confirm(String owner, UUID conversation, Research.Rev r, long generation);

    @Delete("""
            DELETE FROM finance_result WHERE owner_id=#{owner} AND provider='research'
              AND payload#>>'{result,revision,researchId}'=#{id}::text
            """)
    int removeResults(String owner, UUID id);

    @Delete("""
            WITH expired AS (
               SELECT h.owner_id,h.id FROM finance_research h LEFT JOIN assistant_preferences p ON p.owner_id=h.owner_id
               WHERE h.saved_rev IS NULL AND (h.draft_until<=clock_timestamp()
                  OR h.assistant_generation<>coalesce(p.generation,1)
                  OR NOT EXISTS (SELECT FROM conversation_available c WHERE c.id=h.conversation_id AND c.owner_id=h.owner_id
                       AND c.fixture_tools_allowed AND c.fixture_tools_version=h.origin_grant_version))
               ORDER BY h.draft_until LIMIT 100 FOR UPDATE OF h SKIP LOCKED
            ), removed AS (
               DELETE FROM finance_research h USING expired e
                WHERE (h.owner_id,h.id)=(e.owner_id,e.id) RETURNING h.owner_id,h.id
            ) DELETE FROM finance_result r WHERE r.provider='research' AND
                (r.expires_at<=clock_timestamp() OR EXISTS(SELECT FROM removed d WHERE d.owner_id=r.owner_id
                     AND d.id::text=r.payload#>>'{result,revision,researchId}'))
            """)
    void purgeExpired();

    @Delete("""
            DELETE FROM finance_research WHERE owner_id=#{owner} AND conversation_id=#{conversation}
              AND id=#{r.researchId} AND head_rev=#{r.rev}
            """)
    int delete(String owner, UUID conversation, Research.Rev r);
}
