package com.linkmind.channel;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface ActivityMapper {
    String RECORDS = """
            SELECT id, application, thread_id, thread_title, thread_kind, turn, text, decision, decision_text,
                   send_state, turn_state, received_at, work_id, work_title, reply_allowed
            FROM (
                SELECT * FROM assistant_activity_record WHERE owner_id=#{owner}
                UNION ALL
                SELECT n.id,n.owner_id,'wechat',n.target,n.title,'group',coalesce(n.target_turn,n.source_turn),
                       n.material,'NOTICE',n.output,n.state,t.state,n.created_at,
                       CASE WHEN w.grant_version=m.fixture_tools_version THEN w.id END,
                       CASE WHEN w.grant_version=m.fixture_tools_version THEN w.title END,
                       n.state IN ('REVIEW','QUESTION')
                FROM conversation_notice n JOIN conversation m ON m.id=n.main_id AND m.owner_id=n.owner_id
                LEFT JOIN delegated_work w ON w.id=n.work_id
                LEFT JOIN conversation_turn t ON t.id=n.target_turn
                WHERE n.owner_id=#{owner}
            ) activity WHERE owner_id=#{owner}
            """;

    @Select("<script>" + RECORDS + """
            <if test="app != null">AND application=#{app}</if>
            <if test="thread != null">AND thread_id=#{thread}</if>
            <if test="work != null">AND work_id=#{work}</if>
            <if test="pending">AND application='wechat' AND decision IN ('ASK','NOTICE') AND reply_allowed</if>
            <if test="before != null">AND (received_at, id) &lt; (#{before}, #{beforeId})</if>
            ORDER BY received_at DESC, id DESC LIMIT #{limit}
            </script>
            """)
    List<Entry> records(String owner, String app, UUID thread, UUID work, boolean pending,
                        OffsetDateTime before, UUID beforeId, int limit);

    @Select("SELECT count(*) FROM conversation_notice WHERE owner_id=#{owner} AND state IN ('REVIEW','QUESTION')")
    long noticeAttention(String owner);

    @Select(RECORDS + " AND id=#{id}")
    Optional<Entry> entry(String owner, UUID id);

    @Select("""
            SELECT h.conversation_id AS id, h.title, h.kind FROM wechat_thread h
            WHERE h.owner_id=#{owner} AND (EXISTS (SELECT 1 FROM wechat_inbox i WHERE i.owner_id=h.owner_id AND i.thread_id=h.thread_id)
                OR EXISTS (SELECT FROM conversation_notice n WHERE n.owner_id=h.owner_id AND n.target=h.conversation_id))
            ORDER BY h.kind, h.title, h.conversation_id
            """)
    List<ThreadRef> recordedThreads(String owner);

    @Select("""
            SELECT w.id, w.title FROM delegated_work w JOIN conversation main ON main.id=w.main_id
            WHERE main.owner_id=#{owner} AND w.grant_version=main.fixture_tools_version
              AND (EXISTS (SELECT 1 FROM delegated_work_message d WHERE d.work_id=w.id)
                OR EXISTS (SELECT 1 FROM wechat_inbox i WHERE i.owner_id=#{owner} AND i.work_id=w.id)
                OR EXISTS (SELECT FROM conversation_notice n WHERE n.owner_id=#{owner} AND n.work_id=w.id))
            ORDER BY w.updated_at DESC, w.id
            """)
    List<WorkRef> recordedWork(String owner);

    record Entry(UUID id, String application, UUID threadId, String threadTitle, String threadKind, UUID turn, String text,
                 String decision, String decisionText, String sendState, String turnState, OffsetDateTime receivedAt,
                 UUID workId, String workTitle, boolean replyAllowed) {}
    record ThreadRef(UUID id, String title, String kind) {}
    record WorkRef(UUID id, String title) {}
}
