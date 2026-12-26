package com.linkmind.conversation.work;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.ibatis.annotations.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface WorkTriggerMapper {
    record Scope(@JsonIgnore UUID workId, boolean web, boolean followUp, OffsetDateTime until,
                 @JsonIgnore String labels, boolean current, boolean changesOnly, String quietStart, String quietEnd,
                 boolean events, boolean fixed, @JsonIgnore boolean eventOnly, UUID confirmationInstance,
                 @JsonIgnore String members, boolean remindIfMissing) {
        private static final ObjectMapper JSON=new ObjectMapper();
        @JsonProperty public JsonNode confirmations() { return current && members!=null ? JSON.readTree(members) : JSON.createArrayNode(); }
        boolean requiresMembers() { return confirmationInstance!=null; }
        boolean checkRequired() { return changesOnly || eventOnly || requiresMembers(); }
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
            work_waits_for_events(s.work_id) AS events,s.fixed_text IS NOT NULL AS fixed,
            coalesce(p.event_only,false) AS event_only,p.confirmation_instance,
            CASE WHEN p.confirmation_instance IS NOT NULL THEN work_required_members(s.work_id)::text END AS members,
            coalesce(p.remind_if_missing,false) AS remind_if_missing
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
        INSERT INTO work_trigger_policy(work_id,web,follow_up,expires_at,changes_only,quiet_start,quiet_end,
            event_only,confirmation_instance,confirmation_started,remind_if_missing)
        VALUES(#{work},#{scope.web},#{scope.followUp},#{scope.until},#{scope.changesOnly},#{scope.quietStart},#{scope.quietEnd},
            #{scope.eventOnly},CASE WHEN #{scope.requiresMembers} THEN gen_random_uuid() END,
            CASE WHEN #{scope.requiresMembers} OR #{scope.eventOnly} THEN clock_timestamp() END,#{scope.remindIfMissing})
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

    @Insert("""
        INSERT INTO work_confirmation_member(work_id,conversation_id,sender_id,history_id)
        SELECT work_id,conversation_id,#{member.senderId},history_id FROM channel_subscription
        WHERE work_id=#{work} AND conversation_id=#{member.thread} AND bound_version IS NOT NULL AND reply_scope IS NULL
        """)
    int requireMember(UUID work, WorkTriggers.Member member);

    record Restrictions(boolean fixed, boolean requiresMembers) {}

    @Select("""
        SELECT EXISTS(SELECT FROM work_schedule WHERE work_id=#{work} AND fixed_text IS NOT NULL) AS fixed,
               EXISTS(SELECT FROM work_trigger_policy WHERE work_id=#{work} AND confirmation_instance IS NOT NULL) AS requires_members
        """)
    Restrictions restrictions(UUID work);

    @Select("""
        SELECT EXISTS(SELECT FROM work_trigger_policy WHERE work_id=#{work}
                AND (changes_only OR event_only OR confirmation_instance IS NOT NULL))
        """)
    boolean checkRequired(UUID work);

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

    // Assemble the instructions and their provenance in a single statement snapshot.
    // The caller already holds the worker conversation lock. A null turn is a preview.
    @Select(value = """
        WITH prior AS MATERIALIZED (
            SELECT n.* FROM work_valid_check n WHERE n.work_id=#{work}
            ORDER BY n.recorded_at DESC, n.turn_id LIMIT 1
        ), available AS MATERIALIZED (
            SELECT h.conversation_id,h.title,h.kind,h.observe_all,c.application,c.id,c.version,sub.history_id
            FROM work_active_subscription s JOIN channel_subscription sub ON sub.id=s.id
            JOIN channel_thread h ON h.conversation_id=s.conversation_id
            JOIN channel_route c ON c.id=h.connection_id WHERE s.work_id=#{work}
        ), facts AS MATERIALIZED (
            SELECT (SELECT turn_id FROM prior) AS previous_turn,
                coalesce((SELECT jsonb_agg(jsonb_build_object('thread',conversation_id,'connection',id,
                    'version',version,'history',history_id,'observe',observe_all) ORDER BY conversation_id)
                    FROM available),'[]') AS channels,
                coalesce((SELECT jsonb_agg(jsonb_build_object('connection',connection_id,'revision',revision,
                    'position',position) ORDER BY position) FROM work_read_grant WHERE work_id=#{work}),'[]') AS applications
        ), recorded AS (
            INSERT INTO work_prompt_dependency(work_id,turn_id,previous_turn,channels,applications)
            SELECT w.id,t.id,f.previous_turn,f.channels,f.applications
            FROM facts f JOIN delegated_work w ON w.id=#{work}
            JOIN conversation_turn t ON t.conversation_id=w.worker_id AND t.id=#{turn}::uuid
            JOIN work_trigger_policy p ON p.work_id=w.id
            WHERE (f.channels<>'[]' OR f.applications<>'[]' OR f.previous_turn IS NOT NULL)
              AND NOT EXISTS (SELECT FROM work_prompt_dependency d WHERE d.turn_id=t.id
                    AND d.previous_turn IS NOT DISTINCT FROM f.previous_turn
                    AND d.channels=f.channels AND d.applications=f.applications)
        )
        SELECT jsonb_build_object('publicWeb',p.web,'followUp',p.follow_up,'until',p.expires_at,
          'currentSchedule',s.calendar || jsonb_build_object('revision',s.revision,'zone',s.zone,
             'days',coalesce((SELECT jsonb_agg(day ORDER BY day) FROM generate_series(1,7) day
                             WHERE (s.day_mask & (1 << (day-1)))<>0),'[]'),
             'time',s.local_time,'paused',s.paused,'nextAt',CASE WHEN NOT s.paused THEN s.next_at END),
          'currentTriggers',coalesce((SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object(
              'source',i.source,'acceptedAt',i.created_at,'outcome',r.outcome,'scheduledFor',r.scheduled_for,
              'triggeredAt',r.recorded_at)) ORDER BY i.created_at)
              FROM delegated_work_input i LEFT JOIN work_schedule_run r ON i.source='schedule'
                  AND r.work_id=i.work_id AND r.id=CASE WHEN i.source='schedule' THEN i.source_id::uuid END AND r.revision=s.revision
              WHERE i.work_id=s.work_id AND i.turn_id=#{turn}::uuid
                  AND (i.trigger_revision IS NULL OR i.trigger_revision=s.revision)),'[]'),
          'allowedReads',coalesce((SELECT jsonb_agg(jsonb_build_object('id',g.tool_id,'arguments',g.arguments::text)
              ORDER BY g.position) FROM work_read_grant g WHERE g.work_id=p.work_id),'[]'),
          'hasEvents',work_waits_for_events(s.work_id),
          'eventSources',coalesce((SELECT jsonb_agg(jsonb_build_object('target',h.conversation_id,
              'application',h.application,'conversation',h.title,'coverage',CASE WHEN h.observe_all THEN 'ALL'
                    WHEN h.kind='direct' THEN 'DIRECT' ELSE 'ADDRESSED' END) ORDER BY h.conversation_id)
              FROM available h WHERE p.work_id IS NOT NULL),'[]'),
          'changesOnly',p.changes_only,'eventOnly',p.event_only,'remindIfMissing',p.remind_if_missing,
          'confirmations',work_required_members(p.work_id),'instance',p.confirmation_instance,
          'revision',CASE WHEN p.confirmation_instance IS NOT NULL THEN s.revision END,
          'previousCheck',(SELECT jsonb_build_object('note',n.note,'basis',n.basis,'condition',n.condition,
              'coverage',n.coverage,'notified',n.notified,'at',n.recorded_at)
              FROM prior n))::text
        FROM work_schedule s LEFT JOIN work_trigger_policy p ON p.work_id=s.work_id
        WHERE s.work_id=#{work} AND work_sources_current(s.work_id)
        """, affectData = true)
    Optional<String> workerContext(UUID work, UUID turn);

    default Optional<String> context(UUID work) { return workerContext(work,null); }

    @Select("SELECT coalesce((SELECT changes_only FROM work_trigger_policy WHERE work_id=#{work}),false)")
    boolean changesOnly(UUID work);

    @Select("""
        SELECT coalesce((SELECT n.condition='MATCH' AND n.notified FROM work_valid_check n
            WHERE n.work_id=#{work} AND n.coverage='COMPLETE' AND n.condition<>'UNKNOWN'
            ORDER BY n.recorded_at DESC LIMIT 1),false)
        """)
    boolean notified(UUID work);

    @Select("SELECT work_check_evidence(#{work},#{basis}::jsonb,'CLEAR',false,NULL,NULL)")
    boolean validBasis(UUID work, String basis);

    @Select("""
        SELECT work_check_evidence(#{work},#{check.basis}::jsonb,#{check.condition},#{check.finish},
                  #{check.revision}::bigint,#{check.instance}::uuid)
        """)
    boolean validCheck(UUID work, WorkCheck check);

    @Select("SELECT work_missing_at_deadline(#{work},#{turn})")
    boolean missingAtDeadline(UUID work,UUID turn);

    @Insert("""
        INSERT INTO work_check_note(work_id,turn_id,revision,condition,coverage,note,basis,notified,confirmation_instance)
        SELECT s.work_id,#{turn},s.revision,#{condition},#{coverage},#{note},#{basis}::jsonb,#{notified},p.confirmation_instance
        FROM work_schedule s JOIN work_trigger_policy p ON p.work_id=s.work_id WHERE s.work_id=#{work}
        """)
    void remember(UUID work, UUID turn, String condition, String coverage, String note, String basis, boolean notified);

    @Update("""
        UPDATE work_trigger_policy SET confirmation_instance=gen_random_uuid(),confirmation_started=clock_timestamp()
        WHERE work_id=#{work} AND confirmation_instance=#{instance}
        """)
    int confirmed(UUID work, UUID instance);

    // Explicit follow-ups have a rate and a daily ceiling separate from user-defined calendar slots.
    @Select("""
        SELECT NOT EXISTS(SELECT FROM work_trigger_policy p WHERE p.work_id=#{work}
                AND (NOT p.follow_up OR #{due}>=p.expires_at OR #{due}<now()+interval '1 minute'))
            AND (SELECT count(*) FROM work_alarm WHERE work_id=#{work} AND due_at>now()-interval '1 day')<24
        """)
    boolean followUp(UUID work, OffsetDateTime due);
}
