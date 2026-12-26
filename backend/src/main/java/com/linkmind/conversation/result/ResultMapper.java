package com.linkmind.conversation.result;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface ResultMapper {
    record Binding(String owner, UUID conversationId, UUID resultId, String provider, UUID privacyRef,
                   int headRev, UUID activeMessage, OffsetDateTime expiresAt, int endedThrough,
                   UUID turnId, UUID messageId, String messageRevision, int boundRev, int rev,
                   long inputSequence) {
        boolean active() { return messageId.equals(activeMessage) && headRev == rev; }
        ResultProvider.ResultRef ref(int version) {
            return new ResultProvider.ResultRef(owner, conversationId, resultId, version, privacyRef);
        }
    }

    // Re-check both sides of the binding. Never infer Web provenance from the message role alone.
    String VISIBLE = """
            SELECT h.owner_id,h.conversation_id,h.result_id,h.provider,h.privacy_ref,h.head_rev,h.active_message,
                   h.expires_at,h.ended_through,b.turn_id,b.message_id,b.message_revision,b.bound_rev,b.rev,c.last_sequence
            FROM conversation_result h
            JOIN conversation_result_binding b USING(owner_id,result_id)
            JOIN conversation_available c ON c.id=h.conversation_id AND c.owner_id=h.owner_id
            JOIN conversation_turn t ON t.id=b.turn_id AND t.conversation_id=c.id AND t.state='COMPLETED'
            JOIN conversation_message m ON m.id=b.message_id AND m.turn_id=t.id AND m.conversation_id=c.id AND m.role='assistant'
            JOIN conversation_tool_call op ON op.operation_id=b.operation_id AND op.turn_id=t.id
                AND op.state='SUCCEEDED' AND op.access_version=c.fixture_tools_version
            JOIN conversation_web_input w ON w.message_id=b.origin_message AND w.owner_id=h.owner_id
                AND w.conversation_id=c.id AND w.revision=b.origin_revision
            JOIN conversation_message u ON u.id=w.message_id AND u.turn_id=t.id AND u.conversation_id=c.id AND u.role='user'
            LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
            WHERE h.owner_id=#{owner} AND c.entry IN ('MAIN','CHAT') AND c.fixture_tools_allowed
              AND (c.entry='CHAT' OR NOT coalesce(p.paused OR p.deleted,false))
              AND w.assistant_generation=coalesce(p.generation,1) AND t.assistant_generation=w.assistant_generation
              AND encode(sha256(convert_to(u.text,'UTF8')),'hex')=b.origin_revision
              AND encode(sha256(convert_to(m.text,'UTF8')),'hex')=b.message_revision
              AND b.message_id NOT IN (SELECT work_restricted_messages(c.id))
              AND NOT EXISTS (SELECT FROM channel_owner_entry WHERE turn_id=t.id)
              AND NOT EXISTS (SELECT FROM channel_thread WHERE owner_conversation_id=c.id)
            """;

    @Select("<script>" + VISIBLE + """
            <if test="conversation!=null"> AND c.id=#{conversation} </if>
            <if test="turn!=null"> AND b.turn_id=#{turn} </if>
            <if test="result!=null"> AND h.result_id=#{result} </if>
            <if test="messages!=null"> AND b.message_id IN
            <foreach collection="messages" item="id" open="(" separator="," close=")">#{id}</foreach></if>
            ORDER BY m.sequence DESC
            </script>
            """)
    List<Binding> bindings(String owner, UUID conversation, UUID turn, UUID result, List<UUID> messages);

    record Audience(UUID connectionId, long version, String accountId, String threadId, String kind, String title) {}

    String DIRECTORY = """
            FROM channel_thread h JOIN channel_route c ON c.id=h.connection_id AND c.owner_id=h.owner_id
            WHERE h.owner_id=#{owner} AND c.enabled AND c.can_initiate AND h.available
              AND NOT EXISTS (SELECT FROM channel_owner_link l
                  WHERE l.connection_id=c.id AND l.thread_id=h.thread_id)
            """;

    @Select("SELECT h.conversation_id " + DIRECTORY + " ORDER BY h.title,h.conversation_id")
    List<UUID> destinations(String owner);

    @Select("SELECT c.id,c.version,c.account_id,h.thread_id,h.kind,h.title " + DIRECTORY
            + " AND h.conversation_id=#{destination}")
    Optional<Audience> audience(String owner, UUID destination);

    record Proposal(UUID conversationId, boolean proposed, UUID sourceMessage) {}

    @Select("""
            SELECT c.id, op.state='PROPOSED', n.source_message
            FROM conversation_tool_call op
            JOIN conversation_turn t ON t.id=op.turn_id
            JOIN conversation_available c ON c.id=t.conversation_id AND c.owner_id=#{owner}
            LEFT JOIN conversation_notice n ON n.id=op.operation_id
            WHERE t.id=#{turn} AND op.operation_id=#{operation} AND op.tool='propose_message'
              AND ((op.state='PROPOSED' AND t.state='RUNNING' AND n.id IS NULL)
                OR (op.state='SUCCEEDED' AND t.state IN ('RUNNING','COMPLETED')
                    AND n.owner_id=c.owner_id AND n.source_turn=t.id AND n.main_id=c.id AND n.work_id IS NULL
                    AND n.target=#{target} AND n.mode='EXACT' AND n.material=#{material}
                    AND n.composition=CAST(#{composition} AS jsonb)
                    AND n.state IN ('REVIEW','READY','DISPATCHED')))
            """)
    Optional<Proposal> proposal(String owner, UUID turn, UUID operation, UUID target, String material, String composition);

    // This records the result authorization, never a send. Delivery and approval stay in conversation_notice.
    @Insert("""
            INSERT INTO conversation_result_command(owner_id,result_id,command_id,turn_id,fingerprint,state,rev)
            VALUES(#{b.owner},#{b.resultId},#{operation},#{turn},#{digest}||':'||#{generation},'succeeded',#{b.rev})
            ON CONFLICT DO NOTHING
            """)
    void pin(Binding b, UUID operation, UUID turn, String digest, String generation);

    @Select("SELECT id FROM conversation WHERE id=#{conversation} AND owner_id=#{owner} FOR UPDATE")
    Optional<UUID> lock(String owner, UUID conversation);

    @Select("""
            SELECT EXISTS (SELECT FROM conversation_tool_call op
                JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
                JOIN conversation_turn t ON t.id=op.turn_id
                JOIN conversation_model_call final ON final.turn_id=t.id AND final.sequence=#{step}
                JOIN conversation_message reply ON reply.id=final.assistant_message_id AND reply.turn_id=t.id
                WHERE op.operation_id=#{operation} AND t.id=#{turn} AND t.state='RUNNING'
                  AND t.worker_until>clock_timestamp() AND op.state='SUCCEEDED'
                  AND final.assistant_message_id=#{message} AND final.reason='STOP' AND reply.role='assistant'
                  AND mc.input_cutoff>=t.steer_through
                  AND NOT EXISTS (SELECT FROM conversation_message newer JOIN conversation_turn nt ON nt.id=newer.turn_id
                      WHERE newer.conversation_id=t.conversation_id AND newer.role='user'
                        AND newer.sequence>mc.input_cutoff AND nt.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'))
            """)
    boolean eligible(UUID operation, UUID turn, int step, UUID message);

    @Update("""
            UPDATE conversation_message SET text=#{summary}
            WHERE id=#{message} AND turn_id=#{turn} AND role='assistant'
            """)
    int summarize(UUID message, UUID turn, String summary);

    @Insert("""
            INSERT INTO conversation_result(owner_id,result_id,conversation_id,provider,privacy_ref,head_rev,
                active_message,expires_at,creation_operation)
            VALUES (#{ref.owner},#{ref.resultId},#{ref.conversationId},#{provider},#{ref.privacyRef},1,
                #{message},#{expires},#{operation}) ON CONFLICT DO NOTHING
            """)
    int create(ResultProvider.ResultRef ref, String provider, UUID message, OffsetDateTime expires, UUID operation);

    @Insert("""
            INSERT INTO conversation_result_binding(owner_id,result_id,turn_id,message_id,message_revision,
                bound_rev,rev,origin_message,origin_revision,operation_id)
            VALUES(#{ref.owner},#{ref.resultId},#{turn},#{message},#{revision},#{ref.rev},#{ref.rev},
                #{origin},#{originRevision},#{operation})
            """)
    void bind(ResultProvider.ResultRef ref, UUID turn, UUID message, String revision,
              UUID origin, String originRevision, UUID operation);

    @Update("""
            UPDATE conversation_result SET active_message=#{message},head_rev=#{rev},expires_at=#{expires},
                ended_through=CASE WHEN #{endScenario} THEN head_rev ELSE ended_through END
            WHERE owner_id=#{old.owner} AND result_id=#{old.resultId} AND head_rev=#{old.headRev}
                AND active_message=#{old.messageId}
            """)
    int advance(Binding old, UUID message, int rev, OffsetDateTime expires, boolean endScenario);

    @Update("""
            UPDATE conversation_result_binding SET rev=#{rev}
            WHERE owner_id=#{old.owner} AND result_id=#{old.resultId} AND message_id=#{old.messageId}
                AND message_revision=#{old.messageRevision} AND rev=#{old.rev}
            """)
    int display(Binding old, int rev);

    record Entry(UUID turnId, String fingerprint, String contextHash, String state, Integer rev) {}
    String RECEIPT = """
            CASE WHEN state IN ('running','registered')
                AND updated_at < clock_timestamp()-interval '5 minutes' THEN 'unknown' ELSE state END AS state,rev
            FROM conversation_result_command
            """;

    @Select("""
            SELECT turn_id,split_part(fingerprint,':',1) AS request_hash,split_part(fingerprint,':',2) AS context_hash,
            """ + RECEIPT + """
            WHERE owner_id=#{b.owner} AND result_id=#{b.resultId} AND command_id=#{id}
            """)
    Optional<Entry> entry(Binding b, UUID id);

    @Select("SELECT command_id," + RECEIPT + """
            WHERE owner_id=#{owner} AND result_id=#{result} AND turn_id=#{turn} AND command_id=#{id}
            FOR SHARE
            """)
    Optional<Command.Receipt> poll(String owner, UUID turn, UUID result, UUID id);

    @Insert("""
            INSERT INTO conversation_result_command(owner_id,result_id,command_id,turn_id,fingerprint,state)
            VALUES(#{b.owner},#{b.resultId},#{id},#{turn},#{fingerprint}||':'||#{contextHash},'registered')
            """)
    void register(Binding b, UUID id, UUID turn, String fingerprint, String contextHash);

    @Update("""
            UPDATE conversation_result_command SET state=#{state},rev=#{rev},updated_at=clock_timestamp()
            WHERE owner_id=#{b.owner} AND result_id=#{b.resultId} AND command_id=#{id}
              AND (state=#{expected} OR (#{expected}='unknown' AND state='running'
                   AND updated_at < clock_timestamp()-interval '5 minutes'))
            """)
    int settle(Binding b, UUID id, String expected, String state, Integer rev);

    @Insert("""
            INSERT INTO conversation_result_selection(message_id,owner_id,result_id,rev,dataset,row_id,column_id)
            SELECT w.message_id,w.owner_id,#{selection.resultId},#{selection.rev},#{selection.cellId.dataset},
                #{selection.cellId.row},#{selection.cellId.column}
            FROM conversation_web_input w
            WHERE w.message_id=#{message} AND w.owner_id=#{owner} AND w.conversation_id=#{conversation}
            """)
    int select(String owner, UUID conversation, UUID message, ResultLink.Selection selection);

    record Selection(UUID resultId, int rev, String dataset, String row, String column) {}
    @Select("""
            SELECT s.result_id,s.rev,s.dataset,s.row_id,s.column_id FROM conversation_result_selection s
            JOIN conversation_web_input w USING(owner_id,message_id)
            JOIN conversation_message m ON m.id=s.message_id AND m.role='user'
            JOIN conversation_turn t ON t.id=m.turn_id AND t.reason IS DISTINCT FROM 'QUEUE_WITHDRAWN'
            WHERE w.owner_id=#{owner} AND w.conversation_id=#{conversation} AND w.message_id=#{message}
                AND w.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
            """)
    Optional<Selection> selection(String owner, UUID conversation, UUID message);

    record WorkSelection(UUID delivery, String owner, UUID conversation, UUID result, int rev, UUID message) {}

    // One batch for the visible reports. A later edit, another audience or a different revision
    // must not silently replace the result explicitly selected at delegation time.
    @Select("""
            <script>
            SELECT d.id,w.owner_id,w.origin_conversation_id,s.result_id,s.rev,h.active_message
            FROM delegated_work_message d JOIN work_authorized w ON w.id=d.work_id
            JOIN conversation_web_input i ON i.message_id=w.origin_message_id AND i.owner_id=w.owner_id
                AND i.conversation_id=w.origin_conversation_id AND i.revision=w.origin_revision
                AND i.assistant_generation=w.assistant_generation
            JOIN conversation_result_selection s ON s.owner_id=w.owner_id AND s.message_id=i.message_id
            JOIN conversation_result h ON h.owner_id=w.owner_id AND h.result_id=s.result_id
                AND h.conversation_id=w.origin_conversation_id AND h.head_rev=s.rev
            WHERE w.destination_kind='OWNER_WEB' AND w.state IN ('ACTIVE','WAITING','COMPLETED')
                AND d.kind='RESULT' AND work_report_current(d.id,false) AND d.id IN
                 <foreach collection="deliveries" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<WorkSelection> workSelections(List<UUID> deliveries);
}
