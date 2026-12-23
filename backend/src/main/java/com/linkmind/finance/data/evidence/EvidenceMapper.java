package com.linkmind.finance.data.evidence;

import org.apache.ibatis.annotations.*;
import java.time.*;
import java.util.*;

@Mapper
public interface EvidenceMapper {
    @Insert("""
            INSERT INTO finance_document(owner_id,id,revision,source_family,external_doc_id,source_version,issuer_id,
                rights_ref,rights_version,policy_version,mapping_version,extractor_version,fingerprint,information_time,
                public_at,provider_at,system_at,expires_at)
            VALUES(#{owner},#{f.ref.documentId},#{f.ref.rev},#{f.evidence.sourceFamily},#{f.evidence.externalDocId},
                #{f.evidence.sourceVersion},#{f.subject.issuerId},#{f.rightsRef},#{f.rightsVersion},#{policy},
                #{f.ref.mappingVersion},#{f.evidence.extractorVersion},#{f.evidence.fingerprint},#{time.json}::jsonb,
                #{time.published},#{time.provider},#{time.system},#{f.expiresAt}) ON CONFLICT DO NOTHING
            """)
    int document(String owner, Fact f, String policy, Times time);

    record Times(String json, Instant published, Instant provider, Instant system) {}

    @Insert("""
            INSERT INTO finance_fact(owner_id,document_id,revision,fact_key,mapping_version,issuer_id,security_id,
                listing_id,metric,market,period_end,reporting_scope,dimensions,locator,raw_value,value_numeric,
                value_text,unit,currency,scale,presence,qualifiers)
            VALUES(#{owner},#{f.ref.documentId},#{f.ref.rev},#{f.ref.factKey},#{f.ref.mappingVersion},
                #{f.subject.issuerId},#{f.subject.securityId},#{f.subject.listingId},#{f.metric},#{f.market},
                #{f.period.end},#{f.scope},#{dimensions}::jsonb,#{f.evidence.locator},#{f.raw},#{f.value}::numeric,
                #{f.text},#{f.unit},#{f.currency},#{f.scale}::numeric,#{presence},#{qualifiers}::jsonb)
            """)
    void fact(String owner, Fact f, String dimensions, String presence, String qualifiers);

    String KEY = """
            f.document_id=#{ref.documentId} AND f.revision=#{ref.rev}
            AND f.fact_key=#{ref.factKey} AND f.mapping_version=#{ref.mappingVersion}
            """;
    String READ = """
            SELECT ((f.qualifiers - 'dependsOn') || jsonb_build_object(
                'ref',jsonb_build_object('documentId',f.document_id,'rev',f.revision,'factKey',f.fact_key,
                    'mappingVersion',f.mapping_version),
                'metric',f.metric,'market',f.market,'scope',f.reporting_scope,'dimensions',f.dimensions,
                'raw',f.raw_value,'value',f.value_numeric::text,'text',f.value_text,
                'unit',f.unit,'currency',f.currency,'scale',f.scale::text,'time',d.information_time,
                'rightsRef',d.rights_ref,'rightsVersion',d.rights_version,'expiresAt',d.expires_at,
                'evidence',f.qualifiers->'evidence' || jsonb_build_object('sourceFamily',d.source_family,
                    'externalDocId',d.external_doc_id,'sourceVersion',d.source_version,'locator',f.locator,
                    'fingerprint',d.fingerprint,'extractorVersion',d.extractor_version)))::text
            FROM finance_fact f JOIN finance_document d
              ON (d.owner_id,d.id,d.revision)=(f.owner_id,f.document_id,f.revision)
            JOIN finance_current_rights p ON (p.owner_id,p.id)=(d.owner_id,d.rights_ref)
            WHERE f.owner_id=#{owner} AND d.expires_at > statement_timestamp()
              AND p.policy->'permissions'->#{purpose}->>#{destination}='ALLOW'
              AND jsonb_exists(p.policy->'fields',f.metric)
              AND p.rights_version=d.rights_version AND p.policy_version=d.policy_version
              AND NOT EXISTS (
                  SELECT FROM jsonb_array_elements_text(f.qualifiers->'dependsOn') dep(id)
                  WHERE NOT EXISTS (
                      SELECT FROM finance_current_rights other
                      WHERE other.owner_id=f.owner_id AND other.id=dep.id::uuid
                        AND other.policy->'permissions'->#{purpose}->>#{destination}='ALLOW'))
            """;
    String VISIBLE = """
              AND coalesce((f.qualifiers#>>'{period,observedAt}')::timestamptz,'-infinity') <= #{asOf}
              AND coalesce((f.qualifiers#>>'{period,effectiveAt}')::timestamptz,'-infinity') <= #{asOf}
              AND CASE #{view} WHEN 'public' THEN d.public_at WHEN 'provider' THEN d.provider_at
                      WHEN 'system' THEN d.system_at END <= #{asOf}
              AND NOT EXISTS (
                  SELECT FROM finance_document_event e
                  WHERE (e.owner_id,e.document_id,e.revision)=(f.owner_id,f.document_id,f.revision)
                    AND (e.fact_key IS NULL OR e.fact_key=f.fact_key) AND e.event_kind<>'SUPPLEMENT'
                    AND CASE #{view} WHEN 'public' THEN e.public_at WHEN 'provider' THEN e.provider_at
                        WHEN 'system' THEN e.system_at END <= #{asOf})
            """;
    String NOT_WITHDRAWN = """
              AND NOT EXISTS (
                  SELECT FROM finance_document_event w
                  WHERE (w.owner_id,w.document_id,w.revision)=(f.owner_id,f.document_id,f.revision)
                    AND (w.fact_key IS NULL OR w.fact_key=f.fact_key)
                    AND w.event_kind='WITHDRAW' AND w.system_at <= statement_timestamp())
            """;

    @Select(READ + """
            AND (f.document_id,f.revision,f.fact_key,f.mapping_version) IN (
                SELECT "documentId",rev,"factKey","mappingVersion" FROM jsonb_to_recordset(#{refs}::jsonb)
                  AS ref("documentId" uuid,rev int,"factKey" text,"mappingVersion" text))
            """ + VISIBLE + NOT_WITHDRAWN)
    List<String> batch(String owner, String refs, Instant asOf, String view, String purpose, String destination);

    @Select(READ + " AND " + KEY + VISIBLE + NOT_WITHDRAWN)
    Optional<String> resolve(String owner, FactRef ref, Instant asOf, String view, String purpose, String destination);

    @Select(READ + """
            AND f.issuer_id=#{issuer} AND f.metric=#{metric} AND f.period_end BETWEEN #{from} AND #{end}
            AND (#{listing}::uuid IS NULL OR f.listing_id=#{listing})
            AND (#{security}::uuid IS NULL OR f.security_id=#{security})
            """ + VISIBLE + " ORDER BY f.period_end DESC,f.document_id,f.revision,f.fact_key LIMIT 257")
    List<String> history(String owner, UUID issuer, UUID security, UUID listing, String metric, LocalDate from,
                         LocalDate end, Instant asOf, String view, String purpose, String destination);

    @Select("""
            SELECT d.rights_ref FROM finance_document d JOIN finance_current_rights p
              ON (p.owner_id,p.id)=(d.owner_id,d.rights_ref)
            WHERE d.owner_id=#{owner} AND d.id=#{ref.documentId} AND d.revision=#{ref.rev}
              AND d.mapping_version=#{ref.mappingVersion} AND d.expires_at > statement_timestamp()
            """)
    Optional<UUID> source(String owner, FactRef ref);

    @Insert("""
            INSERT INTO finance_document_event(owner_id,document_id,revision,event_id,event_kind,fact_key,
                replacement,information_time,public_at,provider_at,system_at)
            VALUES(#{owner},#{ref.documentId},#{ref.rev},#{id},#{kind},#{key},#{replacement}::jsonb,#{time.json}::jsonb,
                #{time.published},#{time.provider},#{time.system}) ON CONFLICT DO NOTHING
            """)
    int append(String owner, FactRef ref, UUID id, String kind, String key, String replacement, Times time);

    @Select("""
            SELECT e.event_seq,e.event_id,e.event_kind,e.document_id,e.revision,e.fact_key,e.replacement::text,
                e.system_at FROM finance_document_event e
            JOIN finance_document d ON (e.owner_id,e.document_id,e.revision)=(d.owner_id,d.id,d.revision)
            JOIN finance_current_rights p ON (p.owner_id,p.id)=(d.owner_id,d.rights_ref)
            WHERE e.owner_id=#{owner} AND d.issuer_id=#{issuer} AND e.event_seq>#{cursor}
              AND e.system_at <= statement_timestamp() AND d.expires_at>statement_timestamp()
              AND p.policy#>>'{permissions,OBSERVE,OWNER_WEB}'='ALLOW'
              AND NOT EXISTS (
                  SELECT FROM finance_fact f CROSS JOIN LATERAL jsonb_array_elements_text(f.qualifiers->'dependsOn') dep(id)
                  WHERE (f.owner_id,f.document_id,f.revision)=(d.owner_id,d.id,d.revision)
                  AND NOT EXISTS (SELECT FROM finance_current_rights g WHERE g.owner_id=d.owner_id AND g.id=dep.id::uuid
                      AND g.policy#>>'{permissions,OBSERVE,OWNER_WEB}'='ALLOW'))
            ORDER BY e.event_seq LIMIT #{limit}
            """)
    List<Change> changes(String owner, UUID issuer, long cursor, int limit);

    record Change(long seq, UUID id, String kind, UUID documentId, int rev, String key, String replacement, Instant at) {}

    @Insert("""
            INSERT INTO finance_snapshot(owner_id,id,portfolio_version,knowledge_cutoff,knowledge_view,expires_at)
            VALUES(#{owner},#{s.id},#{s.portfolioVersion},#{s.asOf},#{view},#{s.expiresAt})
            """)
    void freeze(String owner, Snapshot s, String view);

    @Insert("""
            <script>INSERT INTO finance_snapshot_member(owner_id,snapshot_id,ordinal,document_id,revision,fact_key,mapping_version)
            VALUES <foreach collection="s.members" item="f" index="i" separator=",">
            (#{owner},#{s.id},#{i},#{f.documentId},#{f.rev},#{f.factKey},#{f.mappingVersion})
            </foreach></script>
            """)
    void members(String owner, Snapshot s);

    @Insert("""
            <script>INSERT INTO finance_snapshot_right(owner_id,snapshot_id,ordinal,rights_ref)
            VALUES <foreach collection="s.rightsRef" item="r" index="i" separator=",">
            (#{owner},#{s.id},#{i},#{r})
            </foreach></script>
            """)
    void grants(String owner, Snapshot s);

    @Select("""
            SELECT jsonb_build_object('id',s.id,'portfolioVersion',s.portfolio_version,'asOf',s.knowledge_cutoff,
                'view',s.knowledge_view,'expiresAt',s.expires_at,
                'members',coalesce((SELECT jsonb_agg(jsonb_build_object('documentId',m.document_id,'rev',m.revision,
                    'factKey',m.fact_key,'mappingVersion',m.mapping_version) ORDER BY m.ordinal)
                    FROM finance_snapshot_member m WHERE m.owner_id=s.owner_id AND m.snapshot_id=s.id),'[]'::jsonb),
                'rightsRef',(SELECT jsonb_agg(r.rights_ref ORDER BY r.ordinal)
                    FROM finance_snapshot_right r WHERE r.owner_id=s.owner_id AND r.snapshot_id=s.id))::text
            FROM finance_snapshot s WHERE owner_id=#{owner} AND id=#{id} AND expires_at>statement_timestamp()
            """)
    Optional<String> load(String owner, UUID id);

    @Select("SELECT f.snapshot_id FROM finance_snapshot_member f WHERE f.owner_id=#{owner} AND " + KEY)
    List<UUID> dependents(String owner, FactRef ref);

    // Identity grants belong to the observation, not just to the view that first displayed it.
    String UNAVAILABLE = """
            (d.expires_at<=current_timestamp OR (d.mapping_version='quote/1' AND EXISTS (
                SELECT FROM finance_fact f CROSS JOIN LATERAL jsonb_array_elements_text(f.qualifiers->'dependsOn') dep(id)
                WHERE (f.owner_id,f.document_id,f.revision)=(d.owner_id,d.id,d.revision)
                AND NOT EXISTS (SELECT FROM finance_current_rights g WHERE g.owner_id=f.owner_id AND g.id=dep.id::uuid))))
            """;

    @Select("SELECT d.owner_id FROM finance_document d WHERE " + UNAVAILABLE + """
            UNION SELECT owner_id FROM finance_snapshot WHERE expires_at<=current_timestamp LIMIT 50
            """)
    List<String> expiredOwners();

    @Delete("""
            DELETE FROM finance_snapshot s WHERE s.owner_id=#{owner} AND (s.expires_at<=current_timestamp OR EXISTS (
                SELECT FROM finance_snapshot_member m JOIN finance_document d
                  ON (m.owner_id,m.document_id,m.revision)=(d.owner_id,d.id,d.revision)
                WHERE (m.owner_id,m.snapshot_id)=(s.owner_id,s.id) AND
            """ + UNAVAILABLE + "))")
    int expireSnapshots(String owner);
    @Delete("DELETE FROM finance_document d WHERE d.owner_id=#{owner} AND " + UNAVAILABLE)
    int expireDocuments(String owner);
    @Update("""
            UPDATE finance_rights SET revoked_at=clock_timestamp()
            WHERE owner_id=#{owner} AND revoked_at IS NULL AND expires_at<=clock_timestamp()
            """)
    int expireRights(String owner);
}
