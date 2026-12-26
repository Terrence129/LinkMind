package com.linkmind.conversation.session;

import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.session.Session.Message;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.MapKey;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface ChatHistoryMapper extends SessionAccess {
    @Select("""
            SELECT m.id, m.turn_id, m.sequence, m.role, m.text, m.model_step, m.client_message_id
            FROM conversation_message m JOIN conversation_turn t ON t.id = m.turn_id
            WHERE m.conversation_id = #{conversation} AND m.id = #{message}
              AND t.state IN ('COMPLETED','INTERRUPTED','FAILED','CANCELLED') AND m.text <> ''
              AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
              AND m.id NOT IN (SELECT work_restricted_messages(#{conversation}))
            """)
    Optional<Message> stableMessage(UUID conversation, UUID message);

    @Select("""
            SELECT c.input_cutoff, c.message_ids::text, c.source_message_ids::text, c.tool_result_ids::text
            FROM conversation_model_call c WHERE c.assistant_message_id = #{message} AND c.accepted_at IS NOT NULL
            ORDER BY c.sequence DESC LIMIT 1
            """)
    Optional<Decision> decision(UUID message);

    @Select("""
            SELECT child_id, parent_id, source_message_id, cut_sequence, fingerprint
            FROM conversation_fork WHERE parent_id = #{parent} AND operation_id = #{operation}
            """)
    Optional<Fork> forkByOperation(UUID parent, UUID operation);

    @Select("""
            SELECT child_id, parent_id, source_message_id, cut_sequence, fingerprint
            FROM conversation_fork WHERE child_id = #{child}
            """)
    Optional<Fork> parent(UUID child);

    @Insert("""
            INSERT INTO conversation_fork(child_id, parent_id, source_message_id, cut_sequence, operation_id, fingerprint)
            VALUES(#{child}, #{parent}, #{source}, #{cut}, #{operation}, #{fingerprint})
            """)
    void saveFork(UUID child, UUID parent, UUID source, long cut, UUID operation, String fingerprint);

    @Insert("""
            INSERT INTO conversation_fork_guard(child_id, source_id, access_version)
            SELECT #{child}, source_id, access_version FROM conversation_fork_guard WHERE child_id = #{parent}
            UNION ALL SELECT #{child}, id, fixture_tools_version FROM conversation WHERE id = #{parent}
            """)
    void inheritGuards(UUID child, UUID parent);

    @Insert("""
            INSERT INTO conversation_fork_fact(child_id, operation_id) VALUES(#{child}, #{operation}) ON CONFLICT DO NOTHING
            """)
    void saveFact(UUID child, UUID operation);

    @Select("""
            SELECT t.conversation_id, tc.operation_id, tc.turn_id, tc.step, tc.batch_index, tc.call_id, tc.tool, tc.definition_version,
                   tc.access_version, tc.argument_hash, tc.state, tc.reason, tc.receipt FROM conversation_fork_fact f JOIN conversation_tool_call tc ON tc.operation_id = f.operation_id
            JOIN conversation_turn t ON t.id = tc.turn_id JOIN conversation c ON c.id = t.conversation_id
            WHERE f.child_id = #{child} AND c.fixture_tools_allowed AND tc.access_version = c.fixture_tools_version
            ORDER BY tc.proposed_at, tc.operation_id
            """)
    List<ToolRow> inheritedFacts(UUID child);

    @Update("""
            UPDATE conversation child SET fixture_tools_allowed = parent.fixture_tools_allowed,
                fixture_tools_version = parent.fixture_tools_version
            FROM conversation parent WHERE child.id = #{child} AND parent.id = #{parent}
            """)
    void inheritToolAccess(UUID child, UUID parent);

    @Insert("""
            <script><choose>
              <when test="quote.feedback == true">
                INSERT INTO conversation_feedback(message_id, source_id, revision)
                VALUES(#{message}, #{quote.messageId}, #{quote.revision})
              </when>
              <otherwise>
                INSERT INTO conversation_quote(message_id, source_id, revision, selection_start, selection_end, text)
                VALUES(#{message}, #{quote.messageId}, #{quote.revision}, #{quote.start}, #{quote.end}, #{text})
              </otherwise>
            </choose></script>
            """)
    void quote(UUID message, Session.Quote quote, String text);

    @MapKey("messageId")
    @Select("""
            <script>
            SELECT * FROM (
                SELECT message_id, source_id, revision, selection_start, selection_end, text, false AS feedback
                FROM conversation_quote
                UNION ALL
                SELECT f.message_id, f.source_id, f.revision, 0, 0, m.text, true
                FROM conversation_feedback f JOIN conversation_message m ON m.id=f.source_id
            ) refs WHERE message_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND NOT EXISTS (SELECT FROM conversation_message src WHERE src.id=refs.source_id
                    AND src.id IN (SELECT work_restricted_messages(src.conversation_id)))
            </script>
            """)
    Map<UUID,Quoted> quoted(@Param("ids") List<UUID> ids);

    default Session.Quote reference(UUID message) {
        var row = quoted(List.of(message)).get(message);
        return row == null ? null : row.reference(row.sourceId(), row.revision());
    }

    default Map<UUID,Quoted> references(List<Message> messages) {
        var ids = messages.stream().filter(m -> "user".equals(m.role())).map(Message::id).toList();
        return ids.isEmpty() ? Map.of() : quoted(ids);
    }

    @Select("""
            <script>
            WITH hits AS (
                SELECT DISTINCT ON (c.id) c.id, c.title, c.archived, m.id AS message_id,
                    CASE WHEN m.id IS NULL THEN c.title ELSE
                        substr(m.text, greatest(1, strpos(lower(m.text), lower(#{query})) - 25), 100) END AS snippet,
                    coalesce(t.created_at, c.updated_at) AS hit_at
                FROM conversation_available c
                LEFT JOIN conversation_message m ON m.conversation_id = c.id
                    AND position(lower(#{query}) in lower(m.text)) &gt; 0
                    AND (m.role='user' AND m.fork_source_id IS NULL OR m.id NOT IN (SELECT work_restricted_messages(c.id)))
                    AND NOT EXISTS (SELECT 1 FROM conversation_turn withdrawn
                        WHERE withdrawn.id = m.turn_id AND withdrawn.reason = 'QUEUE_WITHDRAWN')
                LEFT JOIN conversation_turn t ON t.id = m.turn_id
                WHERE c.owner_id = #{owner} AND c.entry IN ('CHAT','MAIN')
                    AND (c.entry='CHAT' OR EXISTS(SELECT FROM conversation_message msg
                        JOIN conversation_turn visible ON visible.id=msg.turn_id
                        WHERE msg.conversation_id=c.id AND visible.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'))
                    AND NOT EXISTS (SELECT 1 FROM channel_thread w WHERE w.owner_conversation_id=c.id)
                    AND (m.id IS NOT NULL OR position(lower(#{query}) in lower(c.title)) &gt; 0)
                ORDER BY c.id, t.created_at DESC NULLS LAST, m.sequence DESC NULLS LAST
            )
            SELECT id, title, archived, message_id, snippet, hit_at FROM hits
            <if test="before != null">WHERE (hit_at, id) &lt; (#{before}, #{beforeId})</if>
            ORDER BY hit_at DESC, id DESC LIMIT #{limit}
            </script>
            """)
    List<Session.Hit> search(String owner, String query, OffsetDateTime before, UUID beforeId, int limit);

    @Insert("""
            INSERT INTO conversation_web_input(owner_id,conversation_id,message_id,revision,assistant_generation)
            SELECT c.owner_id,c.id,m.id,encode(sha256(convert_to(m.text,'UTF8')),'hex'),t.assistant_generation
              FROM conversation_message m JOIN conversation_turn t ON t.id=m.turn_id
              JOIN conversation c ON c.id=m.conversation_id
             WHERE m.id=#{message} AND m.role='user' AND c.owner_id=#{owner} AND c.entry IN ('CHAT','MAIN')
            """)
    int submitted(String owner, UUID message);

    @Update("""
            UPDATE conversation_web_input web SET revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
            FROM conversation_message m WHERE m.id=#{message} AND web.message_id=m.id
            """)
    int edited(UUID message);

    @Select("SELECT archived FROM conversation WHERE id = #{id}")
    boolean archived(UUID id);

    @Update("UPDATE conversation SET archived = #{archived} WHERE id = #{id}")
    void archive(UUID id, boolean archived);

    @Update("UPDATE conversation SET deleted_at = now() WHERE id = #{id}")
    void delete(UUID id);

    @Select("SELECT EXISTS(SELECT 1 FROM conversation_available WHERE id = #{id})")
    boolean available(UUID id);

    record Decision(long cutoff, String messageIds, String sourceIds, String toolIds) {}
    record Fork(UUID childId, UUID parentId, UUID messageId, long cutoff, String fingerprint) {}
    record Quoted(UUID messageId, UUID sourceId, String revision, int start, int end, String text, boolean feedback) {
        Session.Quote reference(UUID source, String version) {
            return new Session.Quote(source, version, start, feedback ? text.length() : end, feedback);
        }
    }
}
