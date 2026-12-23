package com.linkmind.conversation.work;

import org.apache.ibatis.annotations.*;

import java.time.OffsetDateTime;
import java.util.*;

@Mapper
interface ObservationMapper {
    record Prior(UUID workId, String fingerprint) {}
    record Watch(UUID workId, UUID origin, UUID worker, long version, String state, String title,
                 UUID grantId, Long grantRev, String scope, UUID rightsRef, long rightsVersion,
                 OffsetDateTime startedAt, OffsetDateTime due, OffsetDateTime watermark, String condition,
                 long transition, boolean gap, String latest) {}

    @Select("""
            SELECT w.id,g.fingerprint FROM work_scope_grant g
            JOIN delegated_work w ON w.owner_id=g.owner_id AND w.scope_grant_id=g.id AND w.scope_grant_rev=g.rev
            WHERE g.owner_id=#{owner} AND g.origin_action=#{operation}
            """)
    Optional<Prior> prior(String owner, UUID operation);

    @Insert("""
            INSERT INTO work_scope_grant(owner_id,id,rev,conversation_id,origin_action,fingerprint,scope,expires_at)
            VALUES(#{owner},#{id},#{rev},#{origin},#{operation},#{fingerprint},#{scope}::jsonb,#{expires})
            """)
    void grant(String owner, UUID id, long rev, UUID origin, UUID operation, String fingerprint, String scope,
               OffsetDateTime expires);

    // An inert scheduling receipt satisfies the existing work history contract. It cannot run a model.
    @Insert("""
            INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,reason)
            VALUES(#{turn},#{worker},'WORKER',1,'local','observation','{}','COMPLETED','WORK_SCHEDULED')
            """)
    void receipt(UUID worker, UUID turn);

    @Insert("""
            INSERT INTO delegated_work(id,main_id,worker_id,title,goal,grant_version,state,last_turn_id,
                owner_id,origin_conversation_id,origin_grant_version,assistant_generation,destination_kind,
                scope_grant_id,scope_grant_rev)
            SELECT #{work},a.id,#{worker},#{title},#{title},a.fixture_tools_version,'WAITING',#{turn},
                   #{owner},src.id,src.fixture_tools_version,coalesce(p.generation,1),'OWNER_WEB',g.id,g.rev
            FROM work_scope_grant g
            JOIN conversation_available a ON a.id=#{main} AND a.owner_id=g.owner_id AND a.entry='MAIN'
            JOIN conversation_available src ON src.id=g.conversation_id AND src.owner_id=g.owner_id
            LEFT JOIN assistant_preferences p ON p.owner_id=g.owner_id
            WHERE g.owner_id=#{owner} AND g.id=#{grant} AND g.rev=#{rev} AND g.revoked_at IS NULL
              AND g.expires_at>clock_timestamp() AND NOT coalesce(p.paused OR p.deleted,false)
              AND src.entry IN ('MAIN','CHAT') AND src.fixture_tools_allowed AND a.fixture_tools_allowed
              AND NOT EXISTS (SELECT FROM channel_thread WHERE owner_conversation_id=src.id)
            """)
    int create(String owner, UUID work, UUID main, UUID worker, UUID turn, UUID grant, long rev, String title);

    @Insert("""
            INSERT INTO finance_followup(owner_id,work_id,scope,research_id,research_rev,rights_ref,
                rights_version,expires_at,next_due)
            SELECT w.owner_id,w.id,#{scope}::jsonb,#{spec.researchId},#{spec.rev},#{rights},
                   #{version},#{spec.expiresAt},#{next}
            FROM work_authorized w WHERE w.owner_id=#{owner} AND w.id=#{work}
              AND w.destination_kind='OWNER_WEB' AND w.state='WAITING'
              AND NOT EXISTS(SELECT FROM work_schedule s WHERE s.work_id=w.id)
            """)
    int follow(String owner, UUID work, String scope, ObservationSpec spec, UUID rights, long version, OffsetDateTime next);

    @Update("""
            WITH closed AS (
                UPDATE finance_followup SET ended_at=now() WHERE owner_id=#{owner} AND work_id=#{work}
                  AND ended_at IS NULL RETURNING work_id
            )
            UPDATE work_scope_grant g SET revoked_at=now() FROM delegated_work w JOIN closed f ON w.id=f.work_id
            WHERE g.owner_id=#{owner} AND w.owner_id=g.owner_id AND g.id=w.scope_grant_id AND g.rev=w.scope_grant_rev
            """)
    void stop(String owner, UUID work);

    String WATCH = """
            SELECT w.id,w.origin_conversation_id,w.worker_id,w.version,w.state,w.title,
                   w.scope_grant_id,w.scope_grant_rev,f.scope::text,f.rights_ref,f.rights_version,
                   greatest(f.started_at,(SELECT p.generation_started_at FROM assistant_preferences p WHERE p.owner_id=w.owner_id)),
                   f.next_due,f.watermark,f.condition_state::text,f.transition,f.gap,
                   (SELECT e.evidence::text FROM finance_event e
                    WHERE e.owner_id=w.owner_id AND e.work_id=w.id AND e.delivery_id IS NOT NULL
                    ORDER BY e.transition DESC LIMIT 1)
            FROM work_authorized w JOIN finance_followup f ON f.owner_id=w.owner_id AND f.work_id=w.id
            WHERE w.owner_id=#{owner} AND w.destination_kind='OWNER_WEB'
              AND f.ended_at IS NULL AND f.expires_at>clock_timestamp()
            """;

    @Select(WATCH + """
              AND w.origin_conversation_id=#{origin} AND w.state IN ('WAITING','PAUSED')
            ORDER BY f.next_due,w.id
            """)
    List<Watch> active(String owner, UUID origin);

    @Select(WATCH + " AND w.id=#{work} AND w.state IN ('WAITING','PAUSED')")
    Optional<Watch> watch(String owner, UUID work);

    @Select("""
            SELECT DISTINCT w.main_id FROM work_visible w
            JOIN finance_followup f ON f.owner_id=w.owner_id AND f.work_id=w.id
            WHERE w.owner_id=#{owner} AND f.ended_at IS NULL
              AND (f.expires_at<=now() OR (w.state='WAITING' AND f.next_due<=now()))
            """)
    Optional<UUID> mainDue(String owner);

    @Update("""
            WITH closed AS (
                UPDATE finance_followup SET ended_at=now() WHERE owner_id=#{owner} AND expires_at<=now()
                  AND ended_at IS NULL RETURNING work_id
            )
            UPDATE delegated_work SET version=version+1,state='WITHDRAWN',paused_from=NULL,updated_at=now()
              WHERE owner_id=#{owner} AND id IN (SELECT work_id FROM closed) AND state IN ('WAITING','PAUSED')
            """)
    void expire(String owner);

    @Select(WATCH + " AND w.state='WAITING' AND f.next_due<=now() ORDER BY f.next_due,w.id LIMIT 100")
    List<Watch> due(String owner);

    @Update("""
            UPDATE finance_followup f SET started_at=clock_timestamp(),next_due=#{next},watermark=NULL,
                   gap=false,condition_state=jsonb_build_object('samples','[]'::jsonb,
                       'triggered',coalesce((condition_state->>'triggered')::boolean,false))
            FROM work_authorized w WHERE f.owner_id=#{owner} AND f.work_id=#{work} AND w.id=f.work_id
              AND w.owner_id=f.owner_id AND w.state='PAUSED' AND f.ended_at IS NULL AND f.expires_at>#{next}
            """)
    int resume(String owner, UUID work, OffsetDateTime next);

    @Update("""
            UPDATE finance_followup f SET watermark=#{watermark},next_due=#{due},condition_state=#{state}::jsonb,
                   transition=#{transition},gap=#{gap}
            FROM work_authorized w WHERE f.owner_id=#{owner} AND f.work_id=#{work} AND w.id=f.work_id
              AND w.owner_id=f.owner_id AND w.state='WAITING' AND f.ended_at IS NULL AND f.expires_at>clock_timestamp()
            """)
    int advance(String owner, UUID work, OffsetDateTime watermark, OffsetDateTime due, String state, long transition, boolean gap);

    @Insert("""
            INSERT INTO finance_event(owner_id,work_id,logical_event,event_revision,transition,evidence)
            VALUES(#{owner},#{work},#{event},#{revision},#{transition},#{evidence}::jsonb)
            ON CONFLICT DO NOTHING
            """)
    int register(String owner, UUID work, String event, String revision, long transition, String evidence);

    // Hold the referenced rows until the receipt commits. A concurrent delete, grant rotation or
    // withdrawal (an FK insert on the document) must either precede the final check or wait.
    @Select("""
            SELECT id FROM finance_research WHERE owner_id=#{owner} AND id=#{id} FOR KEY SHARE
            """)
    Optional<UUID> holdResearch(String owner,UUID id);

    @Select("""
            WITH refs AS (
                SELECT (e.evidence#>>'{ref,documentId}')::uuid AS id,(e.evidence#>>'{ref,rev}')::int AS rev
                FROM finance_event e WHERE e.owner_id=#{owner} AND e.work_id=#{work}
                UNION
                SELECT e.document_id,e.document_rev FROM finance_followup f JOIN finance_evidence e
                  ON e.owner_id=f.owner_id AND e.research_id=f.research_id AND e.revision=f.research_rev
                WHERE f.owner_id=#{owner} AND f.work_id=#{work}
            )
            SELECT count(*) FROM (
                SELECT d.id FROM refs JOIN finance_document d ON d.id=refs.id AND d.revision=refs.rev
                JOIN finance_rights p ON p.owner_id=d.owner_id AND p.id=d.rights_ref
                WHERE d.owner_id=#{owner} ORDER BY p.id,d.id,d.revision
                FOR SHARE OF p FOR UPDATE OF d
            ) held
            """)
    @Options(flushCache=Options.FlushCachePolicy.TRUE)
    int holdSources(String owner,UUID work);

    @Select(value = """
            INSERT INTO finance_delivery(owner_id,conversation_id,delivery_key,message_id)
            VALUES(#{owner},#{origin},#{key},#{message})
            ON CONFLICT (owner_id,conversation_id,delivery_key)
            DO UPDATE SET message_id=finance_delivery.message_id RETURNING message_id
            """, affectData = true)
    UUID delivery(String owner, UUID origin, String key, UUID message);

    @Update("""
            UPDATE finance_event SET delivery_id=#{message} WHERE owner_id=#{owner} AND work_id=#{work}
            AND logical_event=#{event} AND event_revision=#{revision} AND delivery_id IS NULL
            """)
    int link(String owner, UUID work, String event, String revision, UUID message);

    // Local delivery and its source input are settled together, with no pending input for a model.
    @Insert("""
            INSERT INTO delegated_work_input(work_id,source,source_id,text,accepted_version,turn_id)
            SELECT id,'observation',#{source},#{text},version,last_turn_id FROM work_authorized
            WHERE owner_id=#{owner} AND id=#{work} AND state='WAITING' AND destination_kind='OWNER_WEB'
            """)
    int input(String owner, UUID work, String source, String text);
}
