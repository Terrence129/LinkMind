package com.linkmind.finance.input;

import com.linkmind.finance.data.evidence.EvidenceMapper;
import com.linkmind.finance.portfolio.Portfolio;
import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Mapper
interface PrivateMapper {
    record Context(long grantVersion, Instant clearedAt) {}
    record Header(String owner, UUID id, UUID conversationId, long grantVersion, PrivateInput.Kind kind,
                  UUID importId, UUID confirmId, String fingerprint, UUID rightsRef, long rightsVersion,
                  long privacyEpoch, boolean allowExport, Instant asOf, String baseCurrency, Instant receivedAt,
                  Instant confirmedAt, Instant expiresAt, Instant revokedAt) {
        @Override public String toString() { return "Header[private]"; }
    }
    record Slot(UUID id, UUID inputId) {}

    @Select("""
            SELECT c.fixture_tools_version,o.cleared_at
              FROM conversation_available c LEFT JOIN memory_owner o ON o.owner_id=c.owner_id
              LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
             WHERE c.id=#{conversationId} AND c.owner_id=#{owner} AND c.entry IN ('CHAT','MAIN')
               AND c.fixture_tools_allowed AND (c.entry='CHAT' OR NOT coalesce(p.paused OR p.deleted,false))
               AND NOT EXISTS(SELECT FROM channel_thread WHERE owner_conversation_id=c.id)
            """)
    Context context(String owner, UUID conversationId);

    @Select("SELECT id FROM conversation WHERE id=#{conversationId} AND owner_id=#{owner} FOR UPDATE")
    UUID lock(String owner, UUID conversationId);

    @Select("""
            <script>
            SELECT id FROM finance_rights WHERE owner_id=#{owner} AND id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND revoked_at IS NULL ORDER BY id FOR SHARE
            </script>
            """)
    List<UUID> lockRights(String owner, List<UUID> ids);

    @Select(EvidenceMapper.READ + " AND f.document_id=#{id} AND f.revision=1 "
            + EvidenceMapper.VISIBLE + EvidenceMapper.NOT_WITHDRAWN + " ORDER BY f.fact_key LIMIT 4096")
    List<String> filing(String owner, UUID id, Instant asOf, String view, String purpose, String destination);

    // The first input in a group supplied its random key. Revoking that document does not
    // revoke independently approved later documents that still refer to the same group.
    @Select("""
            SELECT i.id,i.revision,i.kind,'confirmed',i.confirmed_at,least(i.expires_at,d.expires_at,r.expires_at),d.issuer_id
              FROM finance_private_input i
              JOIN finance_document d ON (d.owner_id,d.id,d.revision,d.rights_ref,d.rights_version)
                    =(i.owner_id,i.id,i.revision,i.rights_ref,i.rights_version)
              JOIN finance_private_input root ON root.owner_id=i.owner_id AND root.conversation_id=i.conversation_id
                   AND root.id=d.issuer_id AND root.kind='filing'
              JOIN finance_current_rights r ON r.owner_id=i.owner_id AND r.id=i.rights_ref AND r.rights_version=i.rights_version
             WHERE i.owner_id=#{owner} AND i.conversation_id=#{conversationId} AND i.grant_version=#{grantVersion}
               AND (#{ref}::uuid IS NULL OR i.id=#{ref}) AND i.revoked_at IS NULL AND i.expires_at>statement_timestamp()
               AND i.kind='filing' AND d.source_family='owner' AND d.system_at<=statement_timestamp()
               AND d.expires_at>statement_timestamp() AND r.dataset='filing' AND r.source_family='owner' AND r.protocol='LOCAL'
               AND r.policy#>>'{permissions,OBSERVE,OWNER_WEB}'='ALLOW'
               AND r.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
               AND jsonb_exists(r.policy->'fields','filing')
               AND EXISTS(SELECT FROM finance_fact f WHERE f.owner_id=d.owner_id AND f.document_id=d.id
                    AND f.revision=d.revision AND f.issuer_id=d.issuer_id AND f.security_id IS NULL AND f.listing_id IS NULL
                    AND jsonb_exists(r.policy->'fields',f.metric)
            """ + EvidenceMapper.NOT_WITHDRAWN + ") ORDER BY i.confirmed_at DESC,i.id")
    List<PrivateInput.Series> observed(String owner, UUID conversationId, long grantVersion, UUID ref);

    String HEADER = """
            SELECT owner_id,id,conversation_id,grant_version,kind,import_id,confirm_id,fingerprint,rights_ref,
                   rights_version,privacy_epoch,allow_export,as_of,base_currency,received_at,confirmed_at,expires_at,revoked_at
              FROM finance_private_input
             WHERE owner_id=#{owner} AND conversation_id=#{conversationId} AND revision=1
            """;

    @Select(HEADER + " AND id=#{ref}")
    Header header(String owner, UUID conversationId, UUID ref);

    @Select(HEADER + " AND (import_id=#{key} OR confirm_id=#{key})")
    Header operation(String owner, UUID conversationId, UUID key);

    @Select("""
            SELECT EXISTS(
               SELECT FROM finance_private_input i
               JOIN finance_current_rights r ON r.owner_id=i.owner_id AND r.id=i.rights_ref AND r.rights_version=i.rights_version
                WHERE i.owner_id=#{owner} AND i.conversation_id=#{conversationId} AND i.grant_version=#{grantVersion}
                  AND i.kind='portfolio' AND i.confirmed_at>#{after} AND i.revoked_at IS NULL AND i.expires_at>statement_timestamp()
                  AND jsonb_exists(r.policy->'fields','portfolio')
                  AND r.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
                  AND r.policy#>>'{permissions,CALCULATE,OWNER_WEB}'='ALLOW'
                  AND r.policy#>>'{permissions,REPLAY,OWNER_WEB}'='ALLOW')
            """)
    boolean newerPortfolio(String owner, UUID conversationId, long grantVersion, Instant after);

    @Insert("""
            INSERT INTO finance_private_input(owner_id,id,revision,conversation_id,grant_version,kind,import_id,
                confirm_id,fingerprint,rights_ref,rights_version,privacy_epoch,allow_export,as_of,base_currency,
                received_at,confirmed_at,expires_at)
            VALUES(#{owner},#{id},1,#{conversationId},#{grantVersion},#{kind},#{importId},#{confirmId},#{fingerprint},
                #{rightsRef},#{rightsVersion},#{privacyEpoch},#{allowExport},#{asOf},#{baseCurrency},
                #{receivedAt},#{confirmedAt},#{expiresAt})
            """)
    void save(Header header);

    @Insert("""
            INSERT INTO finance_portfolio_position(owner_id,portfolio_version,revision,ordinal,position_id,kind,
                   instrument,market,quantity,cash,currency,corporate_action_basis,cost)
            SELECT #{owner},#{id},1,ordinality,(p->>'positionId')::uuid,p->>'kind',(p->>'instrument')::uuid,
                   p->>'market',(p->>'quantity')::numeric,(p->>'cash')::numeric,p->>'currency',
                   (p->>'corporateActionBasis')::timestamptz,(p->>'cost')::numeric
              FROM jsonb_array_elements(CAST(#{positions} AS jsonb)) WITH ORDINALITY AS rows(p,ordinality)
            """)
    void savePositions(String owner, UUID id, String positions);

    @Select("""
            SELECT position_id,kind,instrument,market,quantity,cash,currency,corporate_action_basis,cost
              FROM finance_portfolio_position
             WHERE owner_id=#{owner} AND portfolio_version=#{id} AND revision=1 ORDER BY ordinal
            """)
    List<Portfolio.Position> positions(String owner, UUID id);

    @Insert("""
            INSERT INTO finance_portfolio_supplement(owner_id,portfolio_version,revision,ledger,funds)
            VALUES(#{owner},#{id},1,CAST(#{ledger} AS jsonb),CAST(#{funds} AS jsonb))
            """)
    void supplement(String owner, UUID id, String ledger, String funds);

    @Select("""
            SELECT jsonb_build_object('ledger',ledger,'funds',funds)::text
              FROM finance_portfolio_supplement
             WHERE owner_id=#{owner} AND portfolio_version=#{id} AND revision=1
            """)
    String supplementJson(String owner, UUID id);

    @Delete("""
            DELETE FROM finance_portfolio_supplement s USING finance_private_input i
             WHERE i.owner_id=#{owner} AND i.id=#{id} AND i.revoked_at IS NOT NULL
               AND s.owner_id=i.owner_id AND s.portfolio_version=i.id AND s.revision=i.revision
            """)
    void forgetSupplement(String owner, UUID id);

    @Insert("""
            INSERT INTO finance_private_observation(owner_id,input_id,revision,ordinal,kind,instrument,currency,
                   quote_currency,price,multiplier,corporate_action_basis,rate,effective_at,split_ratio,cash_per_share,
                   source,observed_at,received_at,zone,session,delay_status)
            SELECT #{owner},#{id},1,ordinality,
                   CASE WHEN p->>'rate' IS NOT NULL THEN 'fx' WHEN p->>'price' IS NOT NULL THEN 'quote' ELSE 'action' END,
                   (p->>'instrument')::uuid,coalesce(p->>'currency',p->>'from'),p->>'to',
                   (p->>'price')::numeric,(p->>'multiplier')::numeric,(p->>'corporateActionBasis')::timestamptz,
                   (p->>'rate')::numeric,(p->>'effectiveAt')::timestamptz,(p->>'splitRatio')::numeric,
                   (p->>'cashPerShare')::numeric,p->'tick'->>'source',(p->'tick'->>'observedAt')::timestamptz,
                   (p->'tick'->>'receivedAt')::timestamptz,p->'tick'->>'zone',p->'tick'->>'session',p->'tick'->>'delayStatus'
              FROM jsonb_array_elements(CAST(#{rows} AS jsonb)) WITH ORDINALITY AS obs(p,ordinality)
            """)
    void saveObservations(String owner, UUID id, String rows);

    @Select("""
            SELECT jsonb_build_object('asOf',#{asOf}::timestamptz,
                   'quotes',coalesce(jsonb_agg(row ORDER BY ordinal) FILTER(WHERE kind='quote'),'[]'::jsonb),
                   'fx',coalesce(jsonb_agg(row ORDER BY ordinal) FILTER(WHERE kind='fx'),'[]'::jsonb),
                   'actions',coalesce(jsonb_agg(row ORDER BY ordinal) FILTER(WHERE kind='action'),'[]'::jsonb))::text
              FROM (SELECT kind,ordinal,jsonb_strip_nulls(jsonb_build_object(
                       'instrument',instrument,'currency',CASE WHEN kind<>'fx' THEN currency END,
                       'from',CASE WHEN kind='fx' THEN currency END,'to',quote_currency,'price',price::text,
                       'multiplier',multiplier::text,'corporateActionBasis',corporate_action_basis,'rate',rate::text,
                       'effectiveAt',effective_at,'splitRatio',split_ratio::text,'cashPerShare',cash_per_share::text,
                       'tick',jsonb_build_object('source',source,'observedAt',observed_at,'receivedAt',received_at,
                               'zone',zone,'session',session,'delayStatus',delay_status))) AS row
                     FROM finance_private_observation
                    WHERE owner_id=#{owner} AND input_id=#{id} AND revision=1) AS observations
            """)
    String market(Header header);

    @Select("""
            SELECT w.revision
              FROM conversation_web_input w JOIN conversation_message m ON m.id=w.message_id
              JOIN conversation_turn t ON t.id=m.turn_id
              LEFT JOIN assistant_preferences p ON p.owner_id=w.owner_id
             WHERE w.message_id=#{messageId} AND w.conversation_id=#{conversationId} AND w.owner_id=#{owner}
               AND t.state IN ('QUEUED','RUNNING','COMPLETED') AND m.role='user'
               AND w.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
               AND w.assistant_generation=coalesce(p.generation,1)
               AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=t.id)
            """)
    String webRevision(String owner, UUID conversationId, UUID messageId);

    @Select("""
            SELECT EXISTS(SELECT FROM finance_private_binding WHERE message_id=#{messageId})
                OR EXISTS(SELECT FROM conversation_result_selection WHERE message_id=#{messageId})
            """)
    boolean protectedMessage(UUID messageId);

    @Insert("""
            INSERT INTO finance_private_binding(owner_id,conversation_id,message_id,message_revision,ordinal,slot,input_id,revision)
            SELECT #{owner},#{conversationId},m.id,encode(sha256(convert_to(m.text,'UTF8')),'hex'),#{ordinal},#{slot},
                   #{inputId},CASE WHEN #{inputId}::uuid IS NOT NULL THEN 1 END
              FROM conversation_message m JOIN conversation_turn t ON t.id=m.turn_id
              JOIN conversation_web_input w ON w.message_id=m.id AND w.owner_id=#{owner}
                   AND w.conversation_id=m.conversation_id AND w.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
             WHERE m.id=#{messageId} AND m.conversation_id=#{conversationId} AND m.role='user'
               AND t.entry IN ('MAIN','CHAT') AND t.state='QUEUED'
               AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=t.id)
            """)
    int bind(String owner, UUID conversationId, UUID messageId, int ordinal, UUID slot, UUID inputId);

    String BINDINGS = """
              FROM finance_private_binding b
              JOIN conversation_message m ON m.id=b.message_id AND m.conversation_id=b.conversation_id
              JOIN conversation_turn t ON t.id=m.turn_id
              JOIN conversation_web_input w ON w.message_id=b.message_id AND w.owner_id=b.owner_id
                   AND w.conversation_id=b.conversation_id AND w.revision=b.message_revision
              LEFT JOIN assistant_preferences p ON p.owner_id=b.owner_id
             WHERE w.assistant_generation=coalesce(p.generation,1) AND b.owner_id=#{owner} AND b.conversation_id=#{conversationId}
               AND m.role='user' AND b.message_revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
               AND t.entry IN ('MAIN','CHAT') AND t.state IN ('RUNNING','COMPLETED') AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
               AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=t.id)
            """;

    @Select("SELECT b.slot,b.input_id " + BINDINGS + " AND t.id=#{turnId} AND t.state='RUNNING' ORDER BY m.sequence,b.ordinal")
    List<Slot> slots(String owner, UUID conversationId, UUID turnId);

    @Select("SELECT EXISTS(SELECT " + BINDINGS + " AND b.slot=#{slot})")
    boolean bound(String owner, UUID conversationId, UUID slot);

    @Select(value="""
            UPDATE finance_private_input SET privacy_epoch=privacy_epoch+1
             WHERE owner_id=#{owner} AND id=#{id} AND revision=1 AND revoked_at IS NULL
               AND expires_at>clock_timestamp() RETURNING privacy_epoch
            """,affectData=true)
    Long hide(String owner, UUID id);

    // Withdrawing one licensed upload must not revoke the underlying provider or any other upload.
    @Select("""
            SELECT EXISTS(SELECT FROM finance_rights WHERE owner_id=#{owner} AND id=#{rightsRef}
                 AND rights_version=#{rightsVersion} AND source_family='owner' AND protocol='LOCAL'
                 AND policy->>'basis'='input:'||CAST(#{id} AS text))
            """)
    boolean ownerGrant(Header header);

    @Update("""
            UPDATE finance_private_input SET revoked_at=clock_timestamp(),privacy_epoch=privacy_epoch+1,fingerprint=NULL
             WHERE owner_id=#{owner} AND id=#{id} AND revision=1 AND revoked_at IS NULL
            """)
    int revoke(String owner, UUID id);

    @Delete("""
            DELETE FROM finance_portfolio_position p USING finance_private_input i
             WHERE i.owner_id=#{owner} AND i.id=#{id} AND i.revoked_at IS NOT NULL
               AND p.owner_id=i.owner_id AND p.portfolio_version=i.id AND p.revision=i.revision
            """)
    void forgetPositions(String owner, UUID id);

    @Delete("""
            DELETE FROM finance_private_observation o USING finance_private_input i
             WHERE i.owner_id=#{owner} AND i.id=#{id} AND i.revoked_at IS NOT NULL
               AND o.owner_id=i.owner_id AND o.input_id=i.id AND o.revision=i.revision
            """)
    void forgetMarket(String owner, UUID id);

    @Select("""
            SELECT owner_id,id,conversation_id,grant_version,kind,import_id,confirm_id,fingerprint,rights_ref,
                   rights_version,privacy_epoch,allow_export,as_of,base_currency,received_at,confirmed_at,expires_at,revoked_at
              FROM finance_private_input i
             WHERE i.revoked_at IS NULL AND (i.expires_at<=statement_timestamp() OR EXISTS(
                       SELECT FROM finance_rights r WHERE r.owner_id=i.owner_id AND r.id=i.rights_ref
                         AND r.rights_version=i.rights_version AND r.revoked_at IS NOT NULL)
                     OR EXISTS(SELECT FROM conversation c WHERE c.id=i.conversation_id AND c.deleted_at IS NOT NULL))
             ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED
            """)
    List<Header> expired();

    // E drops snapshots as a unit on revocation. Never retain an orphaned basket or scenario.
    @Delete("""
            DELETE FROM finance_result r WHERE (CAST(#{owner} AS text) IS NULL OR owner_id=#{owner})
              AND (expires_at<=statement_timestamp() OR (provider='filingReview' AND NOT EXISTS (
                  SELECT FROM finance_private_input i JOIN finance_current_rights p
                    ON (p.owner_id,p.id,p.rights_version)=(i.owner_id,i.rights_ref,i.rights_version)
                  WHERE (i.owner_id,i.id,i.revision)=(r.owner_id,r.result_id,r.revision)
                    AND i.kind='filing' AND i.revoked_at IS NULL AND i.expires_at>statement_timestamp()))
                OR (provider='portfolio' AND NOT EXISTS (
                  SELECT FROM finance_snapshot s WHERE s.owner_id=r.owner_id AND s.id=r.snapshot_id)))
            """)
    void purgeResults(String owner);
}
