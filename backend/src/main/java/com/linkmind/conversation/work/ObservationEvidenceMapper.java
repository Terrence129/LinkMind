package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.EvidenceMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Mapper
interface ObservationEvidenceMapper {
    // A local document has its own new grant. Only independently approved owner imports may share a series.
    // All external connections stay bound to the exact grant, including its version.
    String SERIES = """
            encode(sha256(convert_to(jsonb_build_array(
                f.owner_id,#{origin}::uuid,p.source_family,p.market,p.protocol,p.dataset,p.policy_version,p.region,
                CASE WHEN p.protocol='LOCAL' AND p.source_family='owner' THEN 'owner' ELSE p.id::text END,
                f.issuer_id,f.security_id,f.listing_id,f.qualifiers#>>'{subject,counter}',f.metric,
                f.reporting_scope,f.dimensions,f.unit,f.currency,f.mapping_version,
                f.qualifiers->>'taxonomy',f.qualifiers->>'taxonomyVersion',f.qualifiers->>'attribution',
                f.qualifiers->>'comparabilityId',f.qualifiers->>'sign',f.qualifiers#>>'{period,basis}',
                f.qualifiers#>>'{period,session}'
            )::text,'UTF8')),'hex')
            """;

    String ALLOWED = """
              AND p.rights_version=d.rights_version AND p.market=f.market AND p.source_family=d.source_family
              AND NOT EXISTS (
                  SELECT FROM finance_private_input i
                  LEFT JOIN memory_owner m ON m.owner_id=i.owner_id
                  WHERE i.owner_id=d.owner_id AND i.id=d.id AND i.rights_ref=d.rights_ref
                    AND (i.conversation_id<>#{origin}::uuid OR i.revoked_at IS NOT NULL
                      OR i.expires_at<=statement_timestamp() OR m.cleared_at>=i.received_at
                      OR NOT EXISTS (SELECT FROM conversation_available c
                         WHERE c.id=i.conversation_id AND c.owner_id=i.owner_id AND c.fixture_tools_allowed
                           AND c.fixture_tools_version=i.grant_version)))
              AND d.issuer_id=f.issuer_id AND p.dataset<>'portfolio'
              AND p.policy#>>'{permissions,READ,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,OBSERVE,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,CALCULATE,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,RETAIN,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,RETAIN_IDENTIFIER,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,RETAIN_DERIVED,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,RETAIN_DIGEST,OWNER_WEB}'='ALLOW'
              AND p.policy#>>'{permissions,REPLAY,OWNER_WEB}'='ALLOW'
              AND (f.qualifiers#>>'{period,observedAt}' IS NULL OR (f.qualifiers#>>'{period,observedAt}')::timestamptz<=#{asOf})
              AND (f.qualifiers#>>'{period,effectiveAt}' IS NULL OR (f.qualifiers#>>'{period,effectiveAt}')::timestamptz<=#{asOf})
            """;

    record Candidate(String ref, UUID rights, long version, Instant expires, String family, String protocol,
                     String market, String metric, String unit, String scope, String basis, String label) {}

    @Select("""
            SELECT DISTINCT
            """ + SERIES + """
                AS series,p.id,p.rights_version,p.expires_at,p.source_family,p.protocol,f.market,f.metric,
                CASE WHEN f.value_numeric IS NOT NULL AND f.qualifiers#>'{quality,flags}'='[]'::jsonb THEN concat_ws(' ',f.unit,
                    CASE WHEN f.currency NOT IN ('N/A',f.unit) THEN f.currency END) END AS units,
                f.reporting_scope,f.qualifiers#>>'{period,basis}' AS basis,
                (SELECT i.label FROM finance_instrument_version i
                 JOIN finance_current_rights r ON r.owner_id=i.owner_id AND r.id=i.rights_ref
                 WHERE i.owner_id=f.owner_id AND i.instrument_id=coalesce(f.listing_id,f.security_id,f.issuer_id)
                   AND i.valid_from<=f.period_end AND (i.valid_to IS NULL OR i.valid_to>f.period_end)
                   AND jsonb_exists(r.policy->'fields','identity')
                   AND r.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
                   AND r.policy#>>'{permissions,OBSERVE,OWNER_WEB}'='ALLOW'
                   AND (#{model}::text IS NULL OR r.policy->'permissions'->'MODEL'->>#{model}::text='ALLOW')
                 ORDER BY i.valid_from DESC,i.source_version DESC LIMIT 1) AS identity_label
            FROM finance_fact f JOIN finance_document d
              ON (d.owner_id,d.id,d.revision)=(f.owner_id,f.document_id,f.revision)
            JOIN finance_current_rights p ON (p.owner_id,p.id)=(d.owner_id,d.rights_ref)
            WHERE f.owner_id=#{owner} AND d.expires_at>statement_timestamp()
              AND d.system_at<=#{asOf} AND jsonb_exists(p.policy->'fields',f.metric)
              AND (#{model}::text IS NULL OR p.policy->'permissions'->'MODEL'->>#{model}::text='ALLOW')
            """ + ALLOWED + EvidenceMapper.NOT_WITHDRAWN + """
            ORDER BY series,p.expires_at DESC,p.id,units NULLS LAST,identity_label
            LIMIT 4097
            """)
    List<Candidate> catalog(String owner, UUID origin, String model, Instant asOf);

    // Reuse the same evidence decoding and visibility rules as a foreground read. No arbitrary field lookups.
    @Select(EvidenceMapper.READ + ALLOWED + EvidenceMapper.VISIBLE + EvidenceMapper.NOT_WITHDRAWN + """
            AND d.system_at>=#{after} AND
            """ + SERIES + """
            =#{series}
            ORDER BY d.system_at,d.id,d.revision,f.fact_key LIMIT 513 OFFSET #{offset}
            """)
    List<String> changes(String owner, UUID origin, String series, Instant after, Instant asOf,
                         String view, String purpose, String destination, int offset);

    // The previous state may depend on several independently licensed imports. A missing document is not a recovery.
    @Select("""
            SELECT NOT EXISTS(
              SELECT FROM finance_event e WHERE e.owner_id=#{owner} AND e.work_id=#{work}
                AND e.evidence->'ref' IS NOT NULL AND NOT EXISTS(
                  SELECT FROM finance_document d
                  JOIN finance_current_rights p ON p.owner_id=d.owner_id AND p.id=d.rights_ref
                  WHERE d.owner_id=#{owner} AND d.id=(e.evidence#>>'{ref,documentId}')::uuid
                    AND d.revision=(e.evidence#>>'{ref,rev}')::int AND d.expires_at>statement_timestamp()
                    AND p.rights_version=d.rights_version AND p.policy#>>'{permissions,OBSERVE,OWNER_WEB}'='ALLOW'
                    AND NOT EXISTS(SELECT FROM finance_document_event r
                        WHERE (r.owner_id,r.document_id,r.revision)=(d.owner_id,d.id,d.revision)
                        AND r.event_kind='WITHDRAW' AND r.system_at<=statement_timestamp()
                        AND (r.fact_key IS NULL OR r.fact_key=e.evidence#>>'{ref,factKey}'))
                ))
            """)
    boolean retained(String owner, UUID work);
}
