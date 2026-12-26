package com.linkmind.channel.activity;

import com.linkmind.conversation.notice.NoticeMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface ActivityMapper {
    String NOTICE_PENDING = """
            (n.state='QUESTION' OR (n.state='REVIEW' AND n.composition->>'auto' IS DISTINCT FROM 'true')
             OR (n.state IN ('FAILED','UNKNOWN') AND n.acknowledged_state IS DISTINCT FROM n.state))
            """;

    String RECORDS = """
            SELECT id, application, coalesce((SELECT c.label FROM channel_resource r JOIN channel_connection c ON c.id=r.connection_id
              WHERE r.conversation_id=activity.thread_id), application) AS label, thread_id, thread_title, thread_kind, coalesce(origin.turn_id,activity.turn) AS turn,
                   CASE WHEN visibility.allowed THEN text ELSE '来源已失效' END AS text, decision,
                   CASE WHEN visibility.allowed THEN decision_text END AS decision_text,
                   send_state, CASE WHEN decision='PRIVATE' THEN
                       (SELECT t.state FROM channel_event i JOIN conversation_turn t ON t.id=i.private_turn_id
                        WHERE i.id=activity.id) ELSE coalesce(execution.state,turn_state) END, received_at, work_id,
                   CASE WHEN work_title IS NOT NULL THEN (SELECT work_safe_title(w.accepted_operation,activity.work_title)
                       FROM delegated_work w WHERE w.id=activity.work_id) END AS work_title,
                   CASE WHEN decision='ASK' THEN EXISTS(SELECT FROM channel_open_question q WHERE q.id=activity.id)
                     ELSE reply_allowed END AS reply_allowed,
                   execution.reason, (SELECT count(*) FROM conversation_model_call mc
                        WHERE mc.turn_id=execution.execution_id AND mc.retry_of IS NOT NULL) AS retries,
                   voice.verified, voice.total,
                   CASE WHEN visibility.allowed THEN (SELECT i.send_detail FROM channel_event i
                       WHERE i.id=activity.id AND i.owner_id=activity.owner_id) END AS send_detail, activity.notice_kind
            FROM (
                SELECT a.*, NULL::text AS notice_kind FROM assistant_activity_record a WHERE a.owner_id=#{owner}
                  AND (a.work_id IS NULL OR EXISTS (SELECT FROM work_visible w WHERE w.owner_id=a.owner_id AND w.id=a.work_id))
                UNION ALL
                SELECT n.id,n.owner_id,c.application,n.target,n.title,h.kind,coalesce(n.target_turn,n.source_turn),
                       CASE WHEN privacy.restricted THEN '这条通知的内容受限'
                            WHEN n.composition->>'kind'='TEXT' AND n.mode IN ('SEND','EXACT')
                            THEN coalesce(n.dispatch_payload->>'text',n.output,n.material) ELSE n.material END,
                       'NOTICE',CASE WHEN NOT privacy.restricted THEN coalesce(n.dispatch_payload->>'text',n.output) END,
                       CASE WHEN n.state='REVIEW' AND n.composition->>'auto'='true' THEN 'READY' ELSE n.state END,
                       t.state,n.created_at,
                       CASE WHEN w.origin_grant_version=m.fixture_tools_version THEN w.id END,
                       CASE WHEN w.origin_grant_version=m.fixture_tools_version THEN w.title END,
                       """ + NOTICE_PENDING + """
                       ,n.composition->>'kind'
                FROM conversation_notice n JOIN channel_connection c ON c.id=n.connection_id
                JOIN channel_resource h ON h.conversation_id=n.target JOIN conversation_available m ON m.id=n.main_id AND m.owner_id=n.owner_id
                LEFT JOIN work_visible w ON w.id=n.work_id AND w.owner_id=n.owner_id
                LEFT JOIN conversation_turn t ON t.id=n.target_turn
                CROSS JOIN LATERAL (SELECT work_turn_restricted(n.source_turn) OR (
                """ + NoticeMapper.USES_RESULT + """
                ) OFFSET 0) privacy(restricted)
                WHERE n.owner_id=#{owner} AND (n.work_id IS NULL OR w.id IS NOT NULL)
            ) activity
            CROSS JOIN LATERAL (SELECT CASE
                WHEN activity.decision='NOTICE' THEN true
                WHEN activity.thread_id IS NULL THEN work_report_current(activity.id,false)
                ELSE channel_event_readable(activity.id) END AS allowed OFFSET 0) visibility
            LEFT JOIN channel_owner_origin origin ON origin.event_id=activity.id AND origin.initial
            LEFT JOIN LATERAL (SELECT t.state,t.reason,t.id AS execution_id FROM conversation_turn t
                WHERE t.id=coalesce(origin.turn_id,activity.turn)) execution ON true
            LEFT JOIN LATERAL (
                SELECT sum(coalesce((p.evidence->>'verified')::int,0)) AS verified,
                       sum(greatest(1,jsonb_array_length(p.evidence->'items'))) AS total
                FROM channel_voice_part p JOIN channel_connection c ON c.id=p.connection_id
                WHERE p.operation_id=activity.id AND c.owner_id=activity.owner_id AND p.source_id IS NOT NULL
            ) voice ON true
            WHERE owner_id=#{owner}
            """;

    @Select("<script>" + RECORDS + """
            <if test="app != null">AND application=#{app}</if>
            <if test="thread != null">AND thread_id=#{thread}</if>
            <if test="work != null">AND (work_id=#{work} OR id IN (SELECT event_id FROM channel_delivery WHERE work_id=#{work}))</if>
            <if test="pending">AND ((decision='NOTICE' AND reply_allowed)
                OR (decision='ASK' AND EXISTS(SELECT FROM channel_open_question q WHERE q.id=activity.id)))</if>
            <if test="before != null">AND (received_at, id) &lt; (#{before}, #{beforeId})</if>
            ORDER BY received_at DESC, id DESC LIMIT #{limit}
            </script>
            """)
    List<Entry> records(String owner, String app, UUID thread, UUID work, boolean pending,
                        OffsetDateTime before, UUID beforeId, int limit);

    @Select("""
            SELECT count(*) FROM conversation_notice n JOIN conversation_available c ON c.id=n.main_id AND c.owner_id=n.owner_id
            WHERE n.owner_id=#{owner}
              AND (n.work_id IS NULL OR EXISTS(SELECT FROM work_visible w WHERE w.owner_id=n.owner_id AND w.id=n.work_id))
              AND
            """ + NOTICE_PENDING)
    long noticeAttention(String owner);

    @Update("""
            UPDATE conversation_notice SET acknowledged_state=state
            WHERE owner_id=#{owner} AND id=#{id} AND version=#{version}
              AND state=#{state} AND state IN ('FAILED','UNKNOWN')
            """)
    int acknowledge(String owner, UUID id, long version, String state);

    @Select(RECORDS + " AND id=#{id}")
    Optional<Entry> entry(String owner, UUID id);

    @Select("""
            SELECT h.conversation_id AS id, h.title, h.kind FROM channel_thread h
            WHERE h.owner_id=#{owner} AND (EXISTS (SELECT 1 FROM channel_event i WHERE i.connection_id=h.connection_id AND i.thread_id=h.thread_id)
                OR EXISTS (SELECT FROM conversation_notice n WHERE n.owner_id=h.owner_id AND n.target=h.conversation_id))
            ORDER BY h.kind, h.title, h.conversation_id
            """)
    List<ThreadRef> recordedThreads(String owner);

    @Select("""
            SELECT w.id, work_safe_title(w.accepted_operation,w.title) AS title FROM work_visible w JOIN conversation main ON main.id=w.main_id
            WHERE main.owner_id=#{owner} AND w.grant_version=main.fixture_tools_version
              AND (EXISTS (SELECT 1 FROM delegated_work_message d WHERE d.work_id=w.id)
                OR EXISTS (SELECT 1 FROM channel_delivery d WHERE d.work_id=w.id)
                OR EXISTS (SELECT FROM conversation_notice n WHERE n.owner_id=#{owner} AND n.work_id=w.id))
            ORDER BY w.updated_at DESC, w.id
            """)
    List<WorkRef> recordedWork(String owner);

    record Entry(UUID id, String application,String label, UUID threadId, String threadTitle, String threadKind, UUID turn, String text,
                 String decision, String decisionText, String sendState, String turnState, OffsetDateTime receivedAt,
                 UUID workId, String workTitle, boolean replyAllowed, String reason, int retries, Integer voiceVerified, Integer voiceTotal,String sendDetail,String noticeKind) {}
    @Select("SELECT DISTINCT application, label FROM channel_connection WHERE owner_id=#{owner} ORDER BY application,label")
    List<App> applications(String owner);
    record App(String application,String label) {}
    record ThreadRef(UUID id, String title, String kind) {}
    record WorkRef(UUID id, String title) {}
}
