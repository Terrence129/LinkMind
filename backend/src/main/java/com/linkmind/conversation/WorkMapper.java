package com.linkmind.conversation;

import com.linkmind.conversation.ConversationStore.Conversation;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface WorkMapper {
    String WORK = """
            SELECT w.id, w.main_id, w.worker_id, w.title, w.goal, w.grant_version, w.version, w.state,
                   w.question, w.event_key, w.last_turn_id, w.paused_from, t.provider, t.model,
                   coalesce(live.state, t.state) AS turn_state,
                   CASE WHEN live.id IS NULL THEN t.reason ELSE live.reason END AS reason,
                   CASE WHEN live.state = 'RUNNING' THEN live.id END AS active_turn_id, w.reasoning_effort,
                   (SELECT a.due_at FROM work_alarm a WHERE a.work_id=w.id AND NOT a.consumed) AS wake_at
            FROM delegated_work w JOIN conversation_turn t ON t.id = w.last_turn_id
            LEFT JOIN LATERAL (
                SELECT id, state, reason FROM conversation_turn
                WHERE conversation_id = w.worker_id AND state IN ('RUNNING','QUEUED') AND w.state = 'ACTIVE'
                ORDER BY (state = 'RUNNING') DESC, coalesce(queue_position, first_sequence)
                LIMIT 1
            ) live ON true
            """;

    @Select("SELECT entry FROM conversation WHERE id = #{id}")
    String entry(UUID id);

    @Select(WORK + " WHERE w.id = #{id}")
    Optional<Item> find(UUID id);

    @Select(WORK + " WHERE w.worker_id = #{id}")
    Optional<Item> worker(UUID id);

    @Select(WORK + " WHERE w.main_id = #{id} ORDER BY w.updated_at DESC, w.id LIMIT 100")
    List<Item> list(UUID id);

    @Select(WORK + """
             WHERE w.main_id=#{main} AND w.grant_version=#{grant}
               AND (NOT #{openOnly} OR w.state IN ('ACTIVE','WAITING','PAUSED'))
               AND (strpos(lower(w.title),lower(#{query}))>0 OR strpos(lower(w.goal),lower(#{query}))>0)
             ORDER BY (w.question IS NOT NULL) DESC,w.updated_at DESC,w.id LIMIT #{limit} OFFSET #{offset}
            """)
    List<Item> discover(UUID main, long grant, boolean openOnly, String query, int limit, int offset);

    @Select(WORK + " WHERE w.main_id = #{id} AND w.state NOT IN ('COMPLETED','WITHDRAWN') ORDER BY w.updated_at DESC, w.id")
    List<Item> open(UUID id);

    @Select("""
            SELECT count(*) FROM delegated_work w JOIN conversation main ON main.id=w.main_id
            WHERE main.owner_id=#{owner} AND w.grant_version=main.fixture_tools_version
              AND w.state='WAITING' AND w.question IS NOT NULL
            """)
    long actionableQuestions(String owner);

    @Select(value = """
            INSERT INTO conversation (id, owner_id, entry, title, fixture_tools_allowed, fixture_tools_version)
            SELECT #{id}, owner_id, 'WORKER', #{title}, fixture_tools_allowed, fixture_tools_version
            FROM conversation WHERE id = #{main}
            RETURNING id, entry, title, updated_at
            """, affectData = true)
    Conversation createWorker(@Param("id") UUID id, @Param("main") UUID main, @Param("title") String title);

    @Insert("""
            INSERT INTO delegated_work(id, main_id, worker_id, accepted_operation, origin_message_id,
                title, goal, grant_version, state, last_turn_id)
            VALUES(#{id}, #{main}, #{worker}, #{operation}, #{origin}, #{title}, #{goal}, #{grant}, 'ACTIVE', #{turn})
            """)
    void create(@Param("id") UUID id, @Param("main") UUID main, @Param("worker") UUID worker,
                @Param("operation") UUID operation, @Param("origin") UUID origin, @Param("title") String title,
                @Param("goal") String goal, @Param("grant") long grant, @Param("turn") UUID turn);

    @Update("""
            UPDATE delegated_work SET version = version + 1, state = #{state}, question = #{question},
                event_key = #{eventKey}, last_turn_id = #{turn}, paused_from = NULL, updated_at = now()
            WHERE id = #{id}
            """)
    void transition(@Param("id") UUID id, @Param("state") String state, @Param("question") String question,
                    @Param("eventKey") String eventKey, @Param("turn") UUID turn);

    @Update("""
            UPDATE delegated_work SET state = 'PAUSED', paused_from = state, last_turn_id = #{turn},
                version = version + 1, updated_at = now() WHERE id = #{id}
            """)
    void pause(@Param("id") UUID id, @Param("turn") UUID turn);

    @Update("UPDATE delegated_work SET version = version + 1, updated_at = now() WHERE id = #{id}")
    void touch(UUID id);

    @Select("SELECT fingerprint FROM delegated_work_command WHERE work_id = #{id} AND operation_id = #{operation}")
    Optional<String> command(@Param("id") UUID id, @Param("operation") UUID operation);

    @Insert("INSERT INTO delegated_work_command(work_id, operation_id, fingerprint) VALUES(#{id}, #{operation}, #{fingerprint})")
    void record(@Param("id") UUID id, @Param("operation") UUID operation, @Param("fingerprint") String fingerprint);

    @Insert("""
            INSERT INTO delegated_work_input(work_id, source, source_id, text, accepted_version)
            VALUES(#{id}, #{source}, #{sourceId}, #{text}, #{version}) ON CONFLICT DO NOTHING
            """)
    int register(@Param("id") UUID id, @Param("source") String source, @Param("sourceId") String sourceId,
                 @Param("text") String text, @Param("version") long version);

    @Select("""
            SELECT source, source_id, text, turn_id FROM delegated_work_input
            WHERE work_id = #{id} AND source = #{source} AND source_id = #{sourceId}
            """)
    Optional<Inbox> input(@Param("id") UUID id, @Param("source") String source, @Param("sourceId") String sourceId);

    @Select("""
            SELECT input.source, input.source_id, input.text, input.turn_id FROM delegated_work_input input
            WHERE input.work_id = #{id} AND input.turn_id IS NULL
              AND (input.source <> 'wechat' OR EXISTS (
                  SELECT 1 FROM wechat_inbox i JOIN wechat_connection c ON c.owner_id=i.owner_id
                  JOIN delegated_work_wechat_source watch ON watch.id=i.watch_id AND watch.work_id=i.work_id
                  WHERE i.id=CASE WHEN input.source='wechat' THEN input.source_id::uuid END AND i.work_id=input.work_id
                    AND c.enabled AND c.version=i.grant_version AND c.account_id=watch.account_id
              ))
            ORDER BY input.created_at, input.source_id
            """)
    List<Inbox> pending(UUID id);

    @Update("""
            UPDATE delegated_work_input SET turn_id = #{turn}, message_id = #{message} WHERE work_id = #{id} AND source = #{source}
                AND source_id = #{sourceId}
            """)
    void delivered(@Param("id") UUID id, @Param("source") String source, @Param("sourceId") String sourceId,
                   @Param("turn") UUID turn, @Param("message") UUID message);

    @Update("UPDATE delegated_work SET reasoning_effort = #{effort}, version = version + 1 WHERE id = #{id}")
    void setReasoningEffort(@Param("id") UUID id, @Param("effort") String effort);

    @Update("UPDATE delegated_work_input SET turn_id = #{turn}, text = #{text} WHERE work_id = #{id} AND message_id = #{message}")
    void retargetInput(@Param("id") UUID id, @Param("message") UUID message, @Param("turn") UUID turn,
                       @Param("text") String text);

    @Insert("INSERT INTO delegated_work_message(id, work_id, version, kind, text) VALUES(#{id}, #{work}, #{version}, #{kind}, #{text})")
    void publish(@Param("id") UUID id, @Param("work") UUID work, @Param("version") long version,
                 @Param("kind") String kind, @Param("text") String text);

    @Select("SELECT id, version, kind, text, created_at FROM delegated_work_message WHERE work_id = #{id} ORDER BY version")
    List<Delivery> deliveries(UUID id);

    @Select("""
            SELECT m.id FROM conversation_message m JOIN conversation_turn t ON t.id = m.turn_id
            JOIN conversation_model_call c ON c.turn_id = t.id AND c.sequence = #{step}
            WHERE t.id = #{turn} AND m.role = 'user' AND jsonb_exists(c.message_ids, m.id::text)
            ORDER BY m.sequence DESC LIMIT 1
            """)
    Optional<UUID> origin(@Param("turn") UUID turn, @Param("step") int step);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM conversation_message m JOIN delegated_work_message d ON d.id = m.client_message_id
                WHERE m.id = #{origin} AND d.work_id = #{work} AND d.kind = 'HAND_BACK'
            )
            """)
    boolean returnedBy(@Param("origin") UUID origin, @Param("work") UUID work);

    @Select("""
            SELECT i.source, i.source_id, i.text, i.turn_id FROM delegated_work_input i
            WHERE i.work_id = #{id} AND i.source = 'human' AND i.turn_id = #{turn}
            ORDER BY i.created_at DESC LIMIT 1
            """)
    Optional<Inbox> latestHuman(@Param("id") UUID id, @Param("turn") UUID turn);

    @Select("""
            SELECT id FROM conversation_turn WHERE conversation_id = #{id} AND state IN ('QUEUED','RUNNING')
            ORDER BY first_sequence
            """)
    List<UUID> liveTurns(UUID id);

    @Select("""
            SELECT id, turn_id, left(text, 4000) AS text FROM conversation_message
            WHERE conversation_id = #{id} AND role = 'assistant' AND text <> ''
            ORDER BY sequence DESC LIMIT 4
            """)
    List<Activity> activity(UUID id);

    @Select("""
            SELECT i.source_id, coalesce(m.text, i.text) AS text, i.turn_id,
                   CASE WHEN m.model_step IS NOT NULL THEN 'APPLIED'
                        WHEN t.state = 'QUEUED' THEN 'QUEUED'
                        WHEN t.state IN ('CANCELLED','FAILED','INTERRUPTED','COMPLETED') THEN 'NOT_APPLIED'
                        ELSE 'RECEIVED' END AS status
            FROM delegated_work_input i
            LEFT JOIN conversation_turn t ON t.id = i.turn_id
            LEFT JOIN conversation_message m ON m.id = i.message_id
            WHERE i.work_id = #{id} AND i.source = 'human'
              AND EXISTS (SELECT 1 FROM delegated_work_command command
                          WHERE command.work_id = i.work_id AND command.operation_id::text = i.source_id)
              AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
            ORDER BY i.created_at DESC, i.source_id LIMIT 12
            """)
    List<InputStatus> inputStatuses(UUID id);

    @Insert("""
            INSERT INTO work_alarm(id,work_id,due_at,reason)
            SELECT #{id},#{work},#{due},#{reason} WHERE #{due}>now()
            ON CONFLICT DO NOTHING
            """)
    int schedule(UUID id, UUID work, OffsetDateTime due, String reason);

    @Select("""
            SELECT a.id,a.work_id,a.reason,a.due_at FROM work_alarm a JOIN delegated_work w ON a.work_id=w.id
            JOIN conversation m ON m.id=w.main_id
            WHERE m.owner_id=#{owner} AND NOT a.consumed AND a.due_at<=now() AND w.state<>'PAUSED'
            ORDER BY a.due_at LIMIT 10
            """)
    List<Alarm> due(String owner);

    @Update("UPDATE work_alarm SET consumed=true WHERE id=#{id} AND NOT consumed AND due_at<=now()")
    int consume(UUID id);

    @Update("UPDATE work_alarm SET consumed=true WHERE work_id=#{work} AND NOT consumed")
    void clearAlarm(UUID work);

    record Alarm(UUID id, UUID workId, String reason, OffsetDateTime dueAt) {}

    record Item(UUID id, UUID mainId, UUID workerId, String title, String goal, long grantVersion, long version,
                String state, String question, String eventKey, UUID lastTurnId, String pausedFrom, String provider, String model,
                String turnState, String reason, UUID activeTurnId, String reasoningEffort, OffsetDateTime wakeAt) {
        boolean closed() { return state.equals("WITHDRAWN") || state.equals("COMPLETED"); }
    }
    record Activity(UUID id, UUID turnId, String text) {}
    record InputStatus(String sourceId, String text, UUID turnId, String status) {}
    record Inbox(String source, String sourceId, String text, UUID turnId) {}
    record Delivery(UUID id, long version, String kind, String text, OffsetDateTime createdAt) {}
}
