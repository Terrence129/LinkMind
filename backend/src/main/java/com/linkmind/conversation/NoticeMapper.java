package com.linkmind.conversation;

import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface NoticeMapper {
    record Notice(UUID id, UUID mainId, UUID sourceTurn, UUID workId, UUID target, String title,
                  String threadId, String mode, String material, String state, long version, UUID targetTurn,
                  String output, String sendId, String serverId) {}

    String ROW = """
            SELECT n.id,n.main_id,n.source_turn,n.work_id,n.target,n.title,h.thread_id,
                   n.mode,n.material,n.state,n.version,n.target_turn,n.output,n.send_id,n.server_id
            FROM conversation_notice n JOIN wechat_thread h ON h.conversation_id=n.target AND h.owner_id=n.owner_id
            """;

    @Select(ROW + " WHERE n.owner_id=#{owner} AND n.state IN ('REVIEW','QUESTION','RUNNING','READY') ORDER BY n.created_at")
    List<Notice> active(String owner);

    @Update("UPDATE conversation_notice SET state='CANCELLED', version=version+1 WHERE work_id=#{work} AND state IN ('REVIEW','QUESTION','RUNNING','READY')")
    void stopWork(UUID work);

    @Select(ROW + " WHERE n.owner_id=#{owner} AND n.id=#{id}")
    Optional<Notice> find(String owner, UUID id);

    @Select(ROW + " WHERE n.owner_id=#{owner} AND n.main_id=#{main} ORDER BY (n.state IN ('REVIEW','QUESTION','READY','RUNNING','UNKNOWN')) DESC,n.created_at DESC LIMIT 40")
    List<Notice> list(String owner, UUID main);

    @Select(ROW + " WHERE n.target=#{target} AND n.state IN ('READY','RUNNING','QUESTION')")
    Optional<Notice> affected(UUID target);

    @Select("SELECT text FROM conversation_message WHERE turn_id=#{turn} AND role='user' ORDER BY sequence LIMIT 1")
    String payload(UUID turn);

    @Update("UPDATE conversation_notice SET state='CANCELLED',version=version+1 WHERE target=#{target} AND state IN ('REVIEW','QUESTION','RUNNING','READY')")
    void invalidate(UUID target);

    @Select(ROW + " WHERE n.target_turn=#{turn} AND n.state='RUNNING'")
    Optional<Notice> running(UUID turn);

    @Select("SELECT EXISTS(SELECT FROM notice_attempt WHERE turn_id=#{turn})")
    boolean internal(UUID turn);

    @Insert("""
            INSERT INTO conversation_notice(id,owner_id,main_id,source_turn,source_message,work_id,watch_id,
                target,title,account_id,grant_version,main_version,mode,material,state)
            SELECT #{id},c.owner_id,m.id,#{turn},#{origin},#{work},#{watch},h.conversation_id,h.title,
                c.account_id,c.version,m.fixture_tools_version,#{mode},#{material},'REVIEW'
            FROM wechat_connection c JOIN wechat_thread h USING(owner_id)
            JOIN conversation m ON m.owner_id=c.owner_id AND m.entry='MAIN'
            WHERE c.owner_id=#{owner} AND c.enabled AND h.available AND h.kind='group'
                AND m.id=#{main} AND h.conversation_id=#{target}
                AND NOT EXISTS (SELECT FROM conversation_notice old WHERE old.target=h.conversation_id
                    AND old.state IN ('UNKNOWN','DISPATCHED','RUNNING','READY','QUESTION','REVIEW'))
            ON CONFLICT DO NOTHING
            """)
    int propose(UUID id, String owner, UUID main, UUID turn, UUID origin, UUID work, UUID watch,
                UUID target, String mode, String material);

    @Select("""
            SELECT EXISTS(SELECT FROM conversation_notice n
              JOIN conversation m ON m.id=n.main_id AND m.owner_id=n.owner_id AND m.fixture_tools_version=n.main_version
              JOIN wechat_connection c ON c.owner_id=n.owner_id AND c.enabled AND c.version=n.grant_version AND c.account_id=n.account_id
              JOIN wechat_thread h ON h.conversation_id=n.target AND h.owner_id=c.owner_id AND h.available AND h.title=n.title
              JOIN conversation_message src ON src.id=n.source_message AND src.turn_id=n.source_turn
              JOIN conversation_turn t ON t.id=n.source_turn
              LEFT JOIN delegated_work w ON w.id=n.work_id
              LEFT JOIN delegated_work_wechat_source s ON s.id=n.watch_id
              WHERE n.id=#{id} AND n.version=#{version} AND t.state NOT IN ('CANCELLED','FAILED')
                AND wechat_reply_memory_current(n.source_turn)
                AND (n.work_id IS NULL OR (w.main_id=m.id AND w.grant_version=m.fixture_tools_version
                    AND w.state IN ('ACTIVE','WAITING') AND s.work_id=w.id AND s.conversation_id=n.target
                    AND s.account_id=n.account_id AND s.reply_scope IS NOT NULL))
                AND NOT EXISTS (SELECT FROM conversation_message newer WHERE newer.conversation_id=src.conversation_id
                    AND newer.role='user' AND newer.sequence>src.sequence)
                AND (n.target_turn IS NULL OR NOT EXISTS (SELECT FROM conversation_message newer
                    JOIN conversation_turn active ON active.id=n.target_turn
                    WHERE newer.conversation_id=n.target AND newer.role='user' AND newer.sequence>active.first_sequence)))
            """)
    boolean current(UUID id, long version);

    @Update("""
            UPDATE conversation_notice SET state='RUNNING',version=version+1,target_turn=#{turn},output=NULL,reply_id=NULL
            WHERE id=#{id} AND version=#{version} AND state IN ('REVIEW','QUESTION','READY','RUNNING')
            """)
    int start(UUID id, long version, UUID turn);

    @Insert("INSERT INTO notice_attempt VALUES(#{turn},#{id},#{version})")
    void attempted(UUID turn, UUID id, long version);

    @Update("""
            UPDATE conversation_notice SET state=#{state},output=#{output},reply_id=#{reply},version=version+1
            WHERE target_turn=#{turn} AND state='RUNNING'
            """)
    int finish(UUID turn, String state, String output, UUID reply);

    @Update("""
            UPDATE conversation_notice SET state='CANCELLED',version=version+1
            WHERE id=#{id} AND version=#{version} AND state IN ('REVIEW','QUESTION','READY','RUNNING')
            """)
    int cancel(UUID id, long version);

    @Select(ROW + """
             WHERE n.owner_id=#{owner} AND n.state IN ('READY','UNKNOWN','DISPATCHED')
               AND (n.checked_at IS NULL OR n.checked_at<now()-interval '5 seconds')
             ORDER BY n.checked_at NULLS FIRST,n.created_at LIMIT 12
            """)
    List<Notice> outbox(String owner);

    @Update("""
            UPDATE conversation_notice SET state='DISPATCHED',version=version+1,checked_at=now()
            WHERE id=#{id} AND version=#{version} AND state='READY'
            """)
    int claim(UUID id, long version);

    @Update("""
            UPDATE conversation_notice SET state=#{state},checked_at=now(),send_id=coalesce(#{send},send_id),
              server_id=coalesce(#{server},server_id),version=version+1
            WHERE id=#{id} AND state IN ('DISPATCHED','UNKNOWN')
            """)
    void receipt(UUID id, String state, String send, String server);

    @Update("""
            UPDATE conversation_notice n SET state='FAILED',version=version+1
              FROM conversation_turn t WHERE n.owner_id=#{owner} AND t.id=n.target_turn AND n.state='RUNNING'
              AND t.state IN ('FAILED','CANCELLED','INTERRUPTED')
            """)
    void recover(String owner);

    @Select("""
            SELECT n.id,n.owner_id FROM conversation_notice n WHERE n.owner_id=#{owner} AND n.work_id IS NOT NULL
              AND n.state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','DRAFT','ASSESS','SKIPPED')
              AND n.state IS DISTINCT FROM n.returned_state ORDER BY created_at LIMIT 12
            """)
    List<Pending> pending(String owner);
    record Pending(UUID id, String ownerId) {}

    @Update("UPDATE conversation_notice SET returned_state=state WHERE id=#{id} AND state=#{state} AND returned_state IS DISTINCT FROM state")
    int returned(UUID id, String state);
}
