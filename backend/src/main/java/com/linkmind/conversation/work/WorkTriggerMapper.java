package com.linkmind.conversation.work;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.ibatis.annotations.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface WorkTriggerMapper {
    record Scope(@JsonIgnore UUID workId, boolean web, boolean followUp, OffsetDateTime until,
                 @JsonIgnore String labels, boolean current, boolean changesOnly, String quietStart, String quietEnd,
                 boolean events, boolean fixed) {
        @JsonProperty public List<String> reads() { return labels == null ? List.of() : labels.lines().toList(); }
    }

    @MapKey("workId")
    @Select("""
        <script>
        SELECT s.work_id,coalesce(p.web,false) AS web,coalesce(p.follow_up,false) AS follow_up,p.expires_at,
            (SELECT string_agg(a.name || ' · ' || g.tool_name,chr(10) ORDER BY g.position)
             FROM work_read_grant g JOIN app_connection a ON a.id=g.connection_id AND a.owner_id=w.owner_id
             WHERE g.work_id=p.work_id AND g.revision=a.version),
            work_sources_current(s.work_id) AS current,coalesce(p.changes_only,false) AS changes_only,p.quiet_start,p.quiet_end,
            work_waits_for_events(s.work_id) AS events,s.fixed_text IS NOT NULL AS fixed
        FROM work_schedule s JOIN delegated_work w ON w.id=s.work_id
        LEFT JOIN work_trigger_policy p ON p.work_id=s.work_id WHERE s.work_id IN
            <foreach collection="list" item="item" open="(" separator="," close=")">#{item.id}</foreach>
        </script>
        """)
    Map<UUID,Scope> scopes(List<WorkAccess.Item> items);

    @Update("""
        WITH previous AS (
            INSERT INTO work_goal_revision(work_id,revision,operation_id,message_id,message_revision,prior_goal,prior_fixed)
            SELECT w.id,s.revision,op.operation_id,m.id,encode(sha256(convert_to(m.text,'UTF8')),'hex'),w.goal,s.fixed_text
            FROM delegated_work w JOIN work_schedule s ON s.work_id=w.id
            JOIN conversation_message m ON m.id=#{message} AND m.conversation_id=w.origin_conversation_id AND m.role='user'
            JOIN conversation_tool_call op ON op.operation_id=#{operation} AND op.turn_id=m.turn_id
                AND op.access_version=w.origin_grant_version
            WHERE w.id=#{work} AND w.version=#{version} AND w.state IN ('WAITING','PAUSED')
            RETURNING work_id
        ), current_plan AS (
            UPDATE work_schedule s SET revision=s.revision+1,
                fixed_text=CASE WHEN s.fixed_text IS NOT NULL THEN #{text} END
            FROM previous p WHERE p.work_id=s.work_id RETURNING s.work_id
        )
        UPDATE delegated_work w SET goal=#{text},version=w.version+1,updated_at=now(),event_key=NULL
        FROM current_plan p WHERE w.id=p.work_id
        """)
    int revise(UUID work,long version,UUID operation,UUID message,String text);

    @Insert("""
        INSERT INTO work_trigger_policy(work_id,web,follow_up,expires_at,changes_only,quiet_start,quiet_end)
        VALUES(#{work},#{scope.web},#{scope.followUp},#{scope.until},#{scope.changesOnly},#{scope.quietStart},#{scope.quietEnd})
        """)
    void bind(UUID work, WorkTriggers.Selection scope);

    @Insert("""
        INSERT INTO work_read_grant(work_id,position,connection_id,revision,app_scope,tool_id,tool_name,arguments)
        VALUES(#{work},#{index},#{source.connection},#{source.version},#{source.appScope},
               #{source.id},#{source.tool},#{source.arguments}::jsonb)
        """)
    void bindRead(UUID work, int index, WorkTriggers.Read source);

    @Select("""
        SELECT EXISTS(SELECT FROM conversation_tool_call t
            CROSS JOIN LATERAL jsonb_array_elements(t.receipt->'conversations') h
            WHERE t.turn_id=#{turn} AND t.state='SUCCEEDED' AND t.tool='find_conversations'
              AND h->>'target'=#{thread}::text AND h->>'watchVersion'=#{version}::text)
        """)
    boolean offered(UUID turn, UUID thread, long version);

    @Select("""
        SELECT EXISTS(SELECT FROM conversation_tool_call t
            WHERE t.turn_id=#{turn} AND t.state='SUCCEEDED' AND t.tool='connector_describe'
              AND t.receipt->>'id'=#{id})
        """)
    boolean described(UUID turn, String id);

    @Insert("""
        INSERT INTO channel_subscription(id,work_id,conversation_id,account_id,bound_version)
        VALUES(gen_random_uuid(),#{work},#{source.thread},#{source.account},#{source.version})
        """)
    void subscribe(UUID work, WorkTriggers.Channel source);

    @Select("""
        SELECT EXISTS(SELECT FROM work_trigger_policy p JOIN work_authorized w ON w.id=p.work_id
            JOIN conversation_message m ON m.id=w.origin_message_id AND m.conversation_id=w.origin_conversation_id
            JOIN conversation_turn t ON t.id=m.turn_id
            WHERE w.worker_id=#{worker} AND p.web AND t.web_search IN ('AUTO','SEARCH')
              AND w.destination_kind='OWNER_WEB' AND w.state IN ('ACTIVE','WAITING') AND work_sources_current(w.id))
        """)
    boolean publicWeb(UUID worker);

    @Update("""
        WITH stopped AS (
            UPDATE conversation_notice SET state='CANCELLED',version=version+1
            WHERE source_turn=#{turn} AND state IN ('REVIEW','RUNNING','QUESTION','READY'))
        UPDATE connector_operation SET state='EXPIRED',resume=false,changed_at=now(),result=NULL
            WHERE source_turn=#{turn} AND state IN ('PENDING','AUTOMATIC')
        """)
    void cancelPending(UUID turn);

    @Select("SELECT work_waits_for_events(#{work})")
    boolean events(UUID work);

    @Select("SELECT work_sources_current(#{work})")
    boolean current(UUID work);

    @Select("""
        SELECT p.work_id FROM work_trigger_policy p JOIN delegated_work w ON w.id=p.work_id
        WHERE w.owner_id=#{owner} AND p.expires_at<=now() AND w.state IN ('WAITING','ACTIVE','PAUSED')
        ORDER BY w.origin_conversation_id,w.worker_id LIMIT 20
        """)
    List<UUID> expired(String owner);

    @Select("""
        SELECT EXISTS(SELECT FROM work_trigger_policy p JOIN delegated_work w ON w.id=p.work_id
            WHERE w.worker_id=#{worker})
        """)
    boolean scoped(UUID worker);

    @Select("""
        SELECT EXISTS(SELECT FROM work_read_grant g JOIN delegated_work w ON w.id=g.work_id
            WHERE w.worker_id=#{worker} AND work_sources_current(w.id))
        """)
    boolean hasReads(UUID worker);

    @Select("""
        SELECT EXISTS(SELECT FROM work_read_grant g JOIN delegated_work w ON w.id=g.work_id
            WHERE w.worker_id=#{worker} AND g.tool_id=#{id} AND g.arguments=CAST(#{args} AS jsonb)
              AND work_sources_current(w.id))
        """)
    boolean permits(UUID worker, String id, String args);

    @Select("""
        SELECT jsonb_build_object('publicWeb', p.web, 'followUp', p.follow_up, 'until',p.expires_at,
          'allowedReads',coalesce((SELECT jsonb_agg(jsonb_build_object('id',g.tool_id,'arguments',g.arguments::text)
              ORDER BY g.position) FROM work_read_grant g WHERE g.work_id=p.work_id),'[]'),
          'hasEvents',work_waits_for_events(p.work_id),
          'eventSources',coalesce((SELECT jsonb_agg(jsonb_build_object('target',h.conversation_id,
              'application',c.application,'conversation',h.title,'coverage',CASE WHEN h.observe_all THEN 'ALL'
                    WHEN h.kind='direct' THEN 'DIRECT' ELSE 'ADDRESSED' END) ORDER BY h.conversation_id)
              FROM work_active_subscription s JOIN channel_thread h ON h.conversation_id=s.conversation_id
              JOIN channel_route c ON c.id=h.connection_id WHERE s.work_id=p.work_id),'[]'),
          'changesOnly',p.changes_only,
          'previousCheck',(SELECT jsonb_build_object('note',n.note,'basis',n.basis,'condition',n.condition,
              'coverage',n.coverage,'notified',n.notified,'at',n.recorded_at)
              FROM work_valid_check n WHERE n.work_id=p.work_id ORDER BY n.recorded_at DESC LIMIT 1))::text
        FROM work_trigger_policy p WHERE p.work_id=#{work} AND work_sources_current(p.work_id)
        """)
    Optional<String> context(UUID work);

    @Select("SELECT coalesce((SELECT changes_only FROM work_trigger_policy WHERE work_id=#{work}),false)")
    boolean changesOnly(UUID work);

    @Select("""
        SELECT coalesce((SELECT n.condition='MATCH' AND n.notified FROM work_valid_check n
            WHERE n.work_id=#{work} AND n.coverage='COMPLETE' AND n.condition<>'UNKNOWN'
            ORDER BY n.recorded_at DESC LIMIT 1),false)
        """)
    boolean notified(UUID work);

    @Select("""
        SELECT NOT EXISTS (
          SELECT FROM jsonb_array_elements(CAST(#{basis} AS jsonb)) b WHERE NOT EXISTS (
            SELECT FROM delegated_work_input i JOIN channel_event e ON e.id=(b->>'eventId')::uuid
              JOIN conversation_message m ON m.id=i.message_id AND m.model_step IS NOT NULL
            WHERE i.work_id=#{work} AND i.source='channel' AND i.source_id=b->>'eventId'
              AND e.sender_verified AND e.sender_id=b->>'senderId'
              AND NOT EXISTS (SELECT FROM work_stale_channel_input stale
                  WHERE stale.work_id=i.work_id AND stale.source_id=i.source_id)))
        """)
    boolean validBasis(UUID work, String basis);

    @Insert("""
        INSERT INTO work_check_note(work_id,turn_id,revision,condition,coverage,note,basis,notified)
        SELECT work_id,#{turn},revision,#{condition},#{coverage},#{note},#{basis}::jsonb,#{notified}
        FROM work_schedule WHERE work_id=#{work}
        """)
    void remember(UUID work, UUID turn, String condition, String coverage, String note, String basis, boolean notified);

    // Explicit follow-ups have a rate and a daily ceiling separate from user-defined calendar slots.
    @Select("""
        SELECT NOT EXISTS(SELECT FROM work_trigger_policy p WHERE p.work_id=#{work}
                AND (NOT p.follow_up OR #{due}>=p.expires_at OR #{due}<now()+interval '1 minute'))
            AND (SELECT count(*) FROM work_alarm WHERE work_id=#{work} AND due_at>now()-interval '1 day')<24
        """)
    boolean followUp(UUID work, OffsetDateTime due);
}
