package com.linkmind.channel;

import com.linkmind.conversation.notice.NoticeMapper;
import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface ChannelMapper {
    record Control(long revision,String action,OffsetDateTime effectiveAt,OffsetDateTime expiresAt) {}

    @Select("SELECT revision,action,effective_at,expires_at FROM channel_control WHERE resource=#{resource} ORDER BY revision DESC LIMIT 1")
    Optional<Control> control(UUID resource);

    @Select("SELECT revision,action,effective_at,expires_at FROM channel_control WHERE resource=#{resource} ORDER BY revision DESC LIMIT 20")
    List<Control> handoffs(UUID resource);

    @Insert("""
        INSERT INTO channel_control(resource,revision,actor,action,effective_at,expires_at)
        VALUES(#{resource},#{change.revision},#{owner},#{change.action},#{change.effectiveAt},#{change.expiresAt})
        """)
    void controlChange(UUID resource,String owner,Control change);

    record Due(String owner,UUID resource) {}
    @Select("""
        SELECT h.owner_id,h.conversation_id FROM channel_control x JOIN channel_thread h ON h.conversation_id=x.resource
        WHERE x.expires_at<=now() AND NOT EXISTS(SELECT FROM channel_control y WHERE y.resource=x.resource AND y.revision>x.revision)
        LIMIT 64
        """)
    List<Due> dueControls();

    @Select("""
        SELECT NOT EXISTS(SELECT FROM channel_dispatch_origin d
          JOIN channel_resource h USING(connection_id,thread_id)
          JOIN LATERAL (SELECT * FROM channel_control WHERE resource=h.conversation_id ORDER BY revision DESC LIMIT 1) x ON true
          WHERE d.id=#{operation} AND d.connection_id=#{connection}
            AND (x.expires_at IS NOT NULL AND x.expires_at>clock_timestamp()
                OR d.started<coalesce(x.expires_at,x.effective_at)))
        """)
    boolean automatic(UUID connection,UUID operation);

    record PendingSend(UUID id,String state,String text) {}
    @Select("""
        SELECT d.id,d.state,CASE WHEN a.id IS NOT NULL AND NOT work_report_current(a.id,false) THEN NULL
            WHEN e.id IS NOT NULL AND NOT channel_event_readable(e.id) THEN NULL
            WHEN n.id IS NOT NULL AND work_turn_restricted(n.source_turn) THEN NULL
            WHEN n.id IS NOT NULL AND (
            """ + NoticeMapper.USES_RESULT + """
            ) THEN NULL ELSE coalesce(e.decision_text,n.output,r.delivery_text,m.text,w.title || E'\\n' || a.text) END AS text
        FROM channel_dispatch_origin d
        LEFT JOIN channel_event e ON e.id=d.id AND e.private_thread_id IS NULL
        LEFT JOIN conversation_notice n ON n.id=d.id
        LEFT JOIN channel_work_notice r ON r.id=d.id
        LEFT JOIN conversation_message m ON m.id=r.reply_id AND m.turn_id=r.source_turn_id
        LEFT JOIN delegated_work_message a ON a.id=r.work_message_id
        LEFT JOIN delegated_work w ON w.id=a.work_id
        WHERE d.connection_id=#{connection} AND d.thread_id=#{thread} AND d.state IN ('DISPATCHED','UNKNOWN')
        ORDER BY d.started DESC,d.id
        """)
    List<PendingSend> uncertain(UUID connection,String thread);

    @Update("""
        UPDATE conversation_notice SET state='CANCELLED',version=version+1 WHERE connection_id=#{connection}
          AND target=#{resource} AND state IN ('REVIEW','RUNNING','QUESTION','READY')
        """)
    void pauseNotices(UUID connection,UUID resource);

    @Update("""
        UPDATE channel_work_notice SET state='CANCELLED' WHERE connection_id=#{connection}
        AND state='QUEUED' AND (thread_id=#{thread} OR question_event IN
          (SELECT id FROM channel_event WHERE connection_id=#{connection} AND thread_id=#{thread}))
        """)
    void pauseWork(UUID connection,String thread);

    @Update("""
        UPDATE channel_event SET send_state='CANCELLED',recent_messages=NULL,quoted_text=NULL
        WHERE connection_id=#{connection} AND private_thread_id=#{thread} AND send_state='QUEUED'
        """)
    void pausePrivate(UUID connection,String thread);

    String INBOUND = """
            SELECT id, owner_id, thread_id, message_id, sender_id, turn_id, grant_version, text, decision,
                   decision_text, decision_at, send_state, send_id, server_id, checked_at, owner_turn, reply_work_id, reply_subscription_id, owner_addressed, private_turn_id, private_thread_id,
                   trigger_kind,reference_server_id,
                   coalesce(quote_digest,encode(sha256(convert_to(quoted_text,'UTF8')),'hex')) AS quote_digest,
                   connection_id,verified_owner
            FROM channel_event WHERE connection_id IN (SELECT id FROM channel_route)
            """;

    String CONNECTIONS = "SELECT owner_id,account_id,own_username,enabled,version,cursor,provider,model,application,label,id FROM channel_route";
    String ROUTES = CONNECTIONS + " WHERE owner_id=#{owner}";

    @Select("<script>"+CONNECTIONS+" WHERE enabled AND application IN "+
            "<foreach collection='apps' item='app' open='(' separator=',' close=')'>#{app}</foreach></script>")
    List<Connection> activeBots(@Param("apps") java.util.Set<String> apps);

    @Update("UPDATE conversation_notice SET state='CANCELLED',version=version+1 WHERE connection_id=#{id} AND state IN ('REVIEW','QUESTION','RUNNING','READY')")
    void cancelBotNotices(UUID id);
    @Insert("""
        INSERT INTO channel_connection(id,owner_id,account_id,own_username,application,label,
            enabled,selected,version,cursor,provider,model,can_initiate,receive_replies,record_memory,reply_search)
        VALUES (#{id},#{owner},#{bot},#{username},#{app},#{label},false,true,1,0,'','',false,false,false,false)
        ON CONFLICT DO NOTHING
        """)
    int bindBot(UUID id,String owner,String bot,String username,String app,String label);

    @Update("""
        UPDATE channel_connection SET enabled=false,selected=false,version=version+1,unbound_at=now()
        WHERE id=#{id} AND owner_id=#{ownerId} AND application=#{application} AND selected AND NOT enabled AND version=#{version}
        """)
    int unbindBot(Connection c);

    @Select(ROUTES + " ORDER BY id")
    List<Connection> connections(String owner);

    @Select(ROUTES + " AND application=#{app}")
    Optional<Connection> application(String owner, String app);

    @Select(ROUTES + " AND id=#{id}")
    Optional<Connection> connection(String owner, UUID id);

    @Select(ROUTES + " AND id=#{id} FOR UPDATE")
    Optional<Connection> lockConnection(String owner, UUID id);

    @Select(ROUTES + " ORDER BY id FOR UPDATE")
    List<Connection> lockConnections(String owner);

    String THREAD_ROUTE = ROUTES + " AND id=(SELECT connection_id FROM channel_thread WHERE conversation_id=#{thread})";

    @Select(THREAD_ROUTE)
    Optional<Connection> forThread(String owner, UUID thread);

    @Select(THREAD_ROUTE + " FOR UPDATE")
    Optional<Connection> lockThreadRoute(String owner, UUID thread);

    @Select(ROUTES + " AND id=(SELECT connection_id FROM channel_event WHERE id=#{event})")
    Optional<Connection> forEvent(String owner, UUID event);

    // A private ingress uses MAIN, whose conversation ID alone cannot identify its sender.
    String TURN_ROUTE = " AND id IN ("
            + "SELECT connection_id FROM channel_event WHERE turn_id=#{turn} OR private_turn_id=#{turn} "
            + "UNION SELECT e.connection_id FROM channel_owner_origin o JOIN channel_event e ON e.id=o.event_id WHERE o.turn_id=#{turn} "
            + "UNION SELECT h.connection_id FROM conversation_turn t JOIN channel_thread h ON h.conversation_id=t.conversation_id WHERE t.id=#{turn})";

    @Select(ROUTES + TURN_ROUTE)
    Optional<Connection> forTurn(String owner, UUID turn);

    @Select(ROUTES + TURN_ROUTE + " FOR UPDATE")
    Optional<Connection> lockTurn(String owner, UUID turn);

    // Hold both grants through the dispatch claim. Opposite directions use the same lock order.
    @Select(ROUTES + " " + """
            AND (id=#{target} OR id IN (
                SELECT e.connection_id FROM channel_owner_origin o JOIN channel_event e ON e.id=o.event_id
                WHERE o.turn_id=#{turn}))
            ORDER BY id FOR UPDATE
            """)
    List<Connection> lockNoticeRoutes(String owner, UUID target, UUID turn);

    default Connection lockThread(String owner, UUID thread) {
        return lockThreadRoute(owner,thread).orElseThrow(ChannelInbox::missing);
    }

    // Empty provider and model follow the catalog default. Existing choices stay pinned.
    record Replies(UUID connection, long revision, String provider, String model, String effort,
                   boolean search, boolean participantSearch) {}

    // Keep both V70 columns in sync. A legacy split grant must not silently widen either audience.
    @Select("""
            SELECT id,reply_revision,provider,model,reply_effort,reply_search,
                   participant_search AND direct_search AS participant_search
            FROM channel_route WHERE owner_id=#{owner} AND id=#{connection}
            """)
    Optional<Replies> replies(String owner, UUID connection);

    @Update("""
            UPDATE channel_route SET provider=#{r.provider}, model=#{r.model}, reply_effort=#{r.effort},
                reply_search=#{r.search}, participant_search=#{r.search} AND #{r.participantSearch},
                direct_search=#{r.search} AND #{r.participantSearch}, reply_revision=reply_revision+1
            WHERE id=#{r.connection} AND owner_id=#{owner} AND reply_revision=#{r.revision}
            """)
    int saveReplies(String owner, Replies r);

    @Insert("""
            INSERT INTO channel_connection(id, owner_id, account_id, own_username, enabled, version, cursor, provider, model, application,label,selected,can_initiate,receive_replies,record_memory)
            VALUES (#{id}, #{ownerId}, #{accountId}, #{ownUsername}, false, 1, 0, '', '', #{application},#{label},true,true,true,true)
            ON CONFLICT DO NOTHING
            """)
    void bindDirectory(Connection connection);

    @Insert("""
            INSERT INTO channel_connection (id, owner_id, account_id, own_username, enabled, version, cursor, provider, model, application,label,selected,can_initiate,receive_replies,record_memory)
            VALUES (#{id}, #{ownerId}, #{accountId}, #{ownUsername}, true, 1, #{cursor}, #{provider}, #{model},#{application},#{label},true,true,true,true)
            ON CONFLICT (owner_id,application) WHERE selected DO UPDATE
              SET enabled=true, version=channel_connection.version+1, cursor=excluded.cursor,
                  provider=excluded.provider, model=excluded.model, reply_revision=channel_connection.reply_revision+1,
                  reply_effort=CASE WHEN channel_connection.provider=excluded.provider
                        AND channel_connection.model=excluded.model THEN channel_connection.reply_effort END
            WHERE channel_connection.id=excluded.id AND channel_connection.version=#{version} AND NOT channel_connection.enabled AND channel_connection.application=excluded.application AND channel_connection.account_id=excluded.account_id
              AND channel_connection.own_username=excluded.own_username
            """)
    int enable(Connection connection);

    @Update("UPDATE channel_route SET enabled=false, version=version+1 WHERE id=#{id} AND owner_id=#{ownerId} AND version=#{version} AND enabled")
    int disable(Connection connection);

    @Update("""
            UPDATE channel_route SET cursor=#{cursor}
            WHERE id=#{c.id} AND owner_id=#{c.ownerId} AND version=#{c.version} AND enabled
              AND cursor=#{c.cursor} AND cursor < #{cursor}
            """)
    int advance(Connection c, long cursor);

    record HistoryScope(String thread, OffsetDateTime since) {}

    @Select("""
            SELECT s.thread_id,s.observed_since FROM channel_memory_scope s
            JOIN channel_route c ON c.id=s.connection_id
            JOIN channel_thread h ON h.connection_id=c.id AND h.thread_id=s.thread_id
            WHERE c.id=#{c.id} AND c.owner_id=#{c.ownerId} AND c.version=#{c.version} AND c.cursor=#{c.cursor}
              AND s.observed_since IS NOT NULL AND (c.archive_read OR h.history_allowed)
            ORDER BY s.thread_id
            """)
    List<HistoryScope> historyScopes(@Param("c") Connection c);

    @Update("""
            UPDATE channel_connection SET cursor=#{head},memory_gap_at=now()
            WHERE id=#{c.id} AND owner_id=#{c.ownerId} AND version=#{c.version} AND selected AND enabled
              AND cursor=#{c.cursor} AND cursor <= #{head}
            """)
    int resumeHistory(Connection c,long head);

    @Select("SELECT EXISTS(SELECT FROM channel_connection WHERE id=#{id} AND memory_gap_at IS NOT NULL)")
    boolean historyGap(UUID id);


    String THREADS = """
            SELECT owner_id,thread_id,conversation_id,title,kind,guidance,owner_conversation_id,available,
                   last_observed_at,guidance_revision,connection_id FROM channel_thread WHERE owner_id=#{owner}
            """;

    @Select(THREADS + " AND connection_id=#{connection} AND thread_id=#{thread}")
    Optional<Thread> thread(String owner, UUID connection, String thread);

    @Select(THREADS + " AND conversation_id=#{id}")
    Optional<Thread> ownedThread(String owner, UUID id);

    @Select("""
            SELECT e.message_id FROM channel_event e JOIN channel_thread h USING (owner_id,connection_id,thread_id)
            WHERE h.owner_id=#{owner} AND h.conversation_id=#{thread} AND h.available AND e.id=#{entry}
            """)
    Optional<String> originalMessage(String owner, UUID thread, UUID entry);

    @Select("""
            <script>
            SELECT DISTINCT s.server_id FROM channel_thread h JOIN (
              SELECT connection_id, coalesce(private_thread_id,thread_id) AS thread_id, server_id
              FROM channel_event WHERE owner_id=#{owner} AND send_state='ACCEPTED'
              UNION ALL
              SELECT n.connection_id,r.thread_id,n.server_id FROM conversation_notice n
              JOIN channel_resource r ON r.connection_id=n.connection_id AND r.conversation_id=n.target
              WHERE n.owner_id=#{owner} AND n.state='ACCEPTED' AND n.mode IN ('SEND','EXACT')
              UNION ALL
              SELECT connection_id,thread_id,server_id FROM channel_work_notice WHERE owner_id=#{owner} AND state='ACCEPTED'
            ) s USING(connection_id,thread_id)
            WHERE h.owner_id=#{owner} AND h.conversation_id=#{thread} AND h.available AND s.server_id IN
            <foreach item="id" collection="ids" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    java.util.Set<String> sentMessages(String owner, UUID thread, List<String> ids);

    @Select(THREADS + " AND connection_id=#{connection} AND available ORDER BY kind,title,conversation_id")
    List<Thread> threads(String owner, UUID connection);

    String SELECTED = " AND conversation_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{ids} AS jsonb)))";

    @Select(THREADS + " AND connection_id=#{connection} AND available" + SELECTED + " ORDER BY kind,title,conversation_id")
    List<Thread> selectedThreads(String owner, UUID connection, String ids);

    String WATCHES = """
            SELECT id, work_id, conversation_id, account_id, reply_scope
            FROM channel_subscription WHERE conversation_id=#{conversation}
            """;

    @Select("SELECT id,work_id,conversation_id,account_id,reply_scope FROM work_active_subscription "
            + "WHERE conversation_id=#{conversation} AND work_sources_current(work_id) ORDER BY work_id")
    List<Watch> watches(UUID conversation);

    @Select(WATCHES + " AND work_id=#{work}")
    Optional<Watch> watch(UUID conversation, UUID work);

    @Insert("""
            <script>
            INSERT INTO channel_delivery(event_id,work_id,subscription_id,history_id)
            SELECT #{event},s.work_id,s.id,s.history_id FROM channel_subscription s
            JOIN (VALUES
                <foreach collection="watches" item="watch" separator=",">(#{watch.workId},#{watch.id})</foreach>
            ) selected(work_id,id) USING (work_id,id)
            </script>
            """)
    void deliver(UUID event,List<Watch> watches);

    @Select("""
            <script>
            SELECT s.work_id,s.id, c.application,c.label,h.observe_all,s.conversation_id AS thread_id, h.title, h.kind, s.reply_scope,
                   h.available AND c.enabled AND c.account_id=s.account_id
                       AND (s.bound_version IS NULL OR s.bound_version=c.version)
                       AND h.thread_id IS DISTINCT FROM linked.thread_id AS available
            FROM channel_subscription s JOIN channel_thread h ON h.conversation_id=s.conversation_id
            JOIN channel_route c ON c.id=h.connection_id AND c.owner_id=h.owner_id
            LEFT JOIN channel_owner_link linked ON linked.connection_id=h.connection_id
            WHERE s.work_id IN <foreach collection="list" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY h.kind, h.title, s.conversation_id
            </script>
            """)
    List<WatchSource> watchSources(List<UUID> ids);

    @Insert("""
            INSERT INTO channel_subscription (id, work_id, conversation_id, account_id, reply_scope, bound_version)
            SELECT #{id},#{workId},#{conversationId},#{accountId},#{replyScope},
                   CASE WHEN p.work_id IS NOT NULL THEN c.version END
            FROM channel_thread h JOIN channel_route c ON c.id=h.connection_id
            LEFT JOIN work_trigger_policy p ON p.work_id=#{workId}
            WHERE h.conversation_id=#{conversationId} AND c.account_id=#{accountId} AND h.available AND c.enabled
              AND (p.work_id IS NULL OR h.observe_all OR c.receive_replies)
              AND NOT EXISTS(SELECT FROM channel_history_work WHERE work_id=#{workId})
            ON CONFLICT (work_id,conversation_id) DO UPDATE
            SET id=excluded.id, reply_scope=excluded.reply_scope, bound_version=excluded.bound_version
            WHERE channel_subscription.work_id=excluded.work_id
              AND channel_subscription.account_id=excluded.account_id
            """)
    int saveWatch(Watch watch);

    @Select("SELECT EXISTS(SELECT FROM channel_subscription WHERE id=#{watch} AND bound_version IS NOT NULL)")
    boolean eventOnly(UUID watch);

    @Delete("DELETE FROM channel_subscription WHERE work_id=#{work} AND conversation_id=#{thread}")
    void removeWatch(UUID work, UUID thread);

    @Update("UPDATE channel_subscription SET id=gen_random_uuid() WHERE work_id=#{work}")
    void invalidateWatchedReplies(UUID work);

    @Insert("""
            INSERT INTO conversation(id, owner_id, entry, title, fixture_tools_allowed)
            VALUES (#{conversationId}, #{ownerId}, 'EXTERNAL', #{title}, false)
            """)
    void createConversation(Thread thread);

    @Insert("""
            INSERT INTO channel_resource(owner_id, thread_id, conversation_id, title, kind, connection_id)
            VALUES (#{ownerId}, #{threadId}, #{conversationId}, #{title}, #{kind}, #{connectionId})
            """)
    void createThread(Thread thread);

    // The caller holds the route lock. Preserve the first conversation title and the last
    // directory title if the same peer straddles two pages. Never move a peer between kinds.
    @Insert("""
            WITH incoming AS (
                SELECT peer->>'id' AS thread_id, peer->>'title' AS title, pos
                FROM jsonb_array_elements(CAST(#{peers} AS jsonb)) WITH ORDINALITY p(peer,pos)
            ), names AS (
                SELECT DISTINCT ON (thread_id) thread_id,title,
                       first_value(title) OVER (PARTITION BY thread_id ORDER BY pos) AS initial_title
                FROM incoming ORDER BY thread_id,pos DESC
            ), missing AS (
                SELECT gen_random_uuid() AS id,n.* FROM names n WHERE NOT EXISTS (
                    SELECT FROM channel_resource h WHERE h.connection_id=#{c.id} AND h.thread_id=n.thread_id)
            ), created AS (
                INSERT INTO conversation(id,owner_id,entry,title,fixture_tools_allowed)
                SELECT id,#{c.ownerId},'EXTERNAL',initial_title,false FROM missing RETURNING id
            ), refreshed AS (
                UPDATE channel_resource h SET title=d.titles->>h.thread_id,available=true
                FROM (SELECT jsonb_object_agg(thread_id,title) AS titles FROM names) d
                WHERE h.connection_id=#{c.id} AND h.kind=#{kind} AND jsonb_exists(d.titles,h.thread_id)
                  AND (h.title IS DISTINCT FROM d.titles->>h.thread_id OR NOT h.available)
            )
            INSERT INTO channel_resource(owner_id,thread_id,conversation_id,title,kind,connection_id)
            SELECT #{c.ownerId},thread_id,id,title,#{kind},#{c.id} FROM missing JOIN created USING(id)
            """)
    void present(Connection c, String kind, String peers);

    @Update("""
            UPDATE channel_resource SET available=true, last_observed_at=now()
            WHERE connection_id=#{connection} AND thread_id=#{thread}
            """)
    void observeThread(UUID connection, String thread);

    @Update("""
            UPDATE channel_resource SET available=false
            WHERE connection_id=#{connection} AND kind=#{kind} AND available
              AND (last_observed_at IS NULL OR last_observed_at < #{started})
              AND thread_id NOT IN (SELECT peer->>'id' FROM jsonb_array_elements(CAST(#{peers} AS jsonb)) peer)
            """)
    void hideMissing(UUID connection, String kind, String peers, OffsetDateTime started);

    @Update("""
            UPDATE channel_resource SET available=false
            WHERE connection_id=#{connection} AND kind='group'
              AND thread_id IN (SELECT jsonb_array_elements_text(CAST(#{departed} AS jsonb)))
              AND (last_observed_at IS NULL OR last_observed_at < #{started})
            """)
    void hideDepartedGroups(UUID connection, String departed, OffsetDateTime started);

    @Update("""
            UPDATE channel_resource SET guidance=#{text}, guidance_revision=guidance_revision+1
            WHERE connection_id=#{connection} AND conversation_id=#{id} AND guidance_revision=#{revision}
            """)
    int guidance(UUID connection, UUID id, String text, long revision);

    String CANCEL_PENDING = """
            UPDATE channel_event SET decision=coalesce(decision,'IGNORE'),send_state='CANCELLED',
                recent_messages=NULL,quoted_text=NULL
            WHERE connection_id=#{connection}
              AND (decision IS NULL OR send_state='QUEUED' OR (decision IN ('ASK','PRIVATE','OWNER') AND send_state IS NULL))
            """;

    @Update(CANCEL_PENDING + " AND (#{thread,jdbcType=VARCHAR} IS NULL OR thread_id=#{thread})")
    void cancelPending(UUID connection, String thread);

    @Update(CANCEL_PENDING + " AND thread_id IN (SELECT thread_id FROM channel_thread WHERE connection_id=#{connection} AND NOT available)")
    void cancelUnavailable(UUID connection);

    @Update(CANCEL_PENDING + """
              AND thread_id=#{thread} AND (message_id=#{message} OR reference_server_id=#{message} OR (recent_messages IS NOT NULL AND
                  (#{message}='' OR recent_messages @> jsonb_build_array(jsonb_build_object('id', CAST(#{message} AS text))))))
            """)
    void cancelChanged(UUID connection, String thread, String message);

    @Select("SELECT thread_id, subject_id, challenge_thread_id, challenge, expires_at, question_mode FROM channel_owner_link WHERE owner_id=#{owner} AND connection_id=#{connection} AND connection_id IN (SELECT id FROM channel_route)")
    Optional<OwnerLink> ownerLink(String owner, UUID connection);

    @Insert("""
            INSERT INTO channel_owner_link(owner_id, challenge_thread_id, challenge, expires_at,connection_id)
            VALUES (#{c.ownerId}, #{thread}, #{challenge}, #{expires}, #{c.id})
            ON CONFLICT (connection_id) DO UPDATE
            SET challenge_thread_id=excluded.challenge_thread_id, challenge=excluded.challenge, expires_at=excluded.expires_at
            """)
    void challenge(Connection c, String thread, String challenge, OffsetDateTime expires);

    @Update("""
            UPDATE channel_owner_link SET thread_id=#{thread}, subject_id=#{subject}, question_mode='AUTO', challenge_thread_id=NULL, challenge=NULL, expires_at=NULL
            WHERE connection_id=#{connection}
            """)
    void link(UUID connection, String thread, String subject);

    @Update("UPDATE channel_resource SET observe_memory_since=NULL,explore=false WHERE connection_id=#{connection} AND thread_id=#{thread} AND (observe_memory_since IS NOT NULL OR explore)")
    int endObservation(UUID connection, String thread);

    @Update("UPDATE channel_resource SET owner_requests=false WHERE owner_requests AND connection_id=#{connection}")
    void clearOwnerRequests(UUID connection);

    @Update("UPDATE channel_route SET version=version+1 WHERE id=#{id} AND owner_id=#{ownerId} AND version=#{version}")
    int changeAccess(Connection c);

    @Select("""
            SELECT c.id FROM conversation c WHERE c.owner_id=#{owner} AND (
                c.entry='MAIN' OR EXISTS (SELECT 1 FROM channel_thread w WHERE w.owner_conversation_id=c.id)
            ) ORDER BY c.id FOR UPDATE OF c
            """)
    List<UUID> lockOwnerConversations(String owner);

    @Select("""
            SELECT EXISTS (
                SELECT FROM channel_route c WHERE c.owner_id=#{owner} AND c.enabled AND c.reply_search
                  AND CASE WHEN #{personal} THEN EXISTS (
                      SELECT FROM channel_owner_entry u
                      LEFT JOIN channel_owner_origin o ON o.turn_id=u.turn_id
                      JOIN channel_event e ON e.connection_id=c.id AND e.owner_id=c.owner_id
                        AND (e.turn_id=u.turn_id OR e.private_turn_id=u.turn_id OR e.id=o.event_id)
                      WHERE u.turn_id=#{turn} AND u.allowed)
                  ELSE c.participant_search AND c.direct_search AND EXISTS (
                      SELECT FROM channel_activity a JOIN channel_event e ON e.id=a.id AND e.connection_id=c.id
                      WHERE a.turn=#{turn} AND a.owner_id=c.owner_id
                        AND a.reply_allowed AND a.decision IS NULL
                        AND a.thread_kind IN ('group','direct'))
                  END
            )
            """)
    boolean searchAllowed(String owner, UUID turn, boolean personal);

    @Update("""
            UPDATE channel_event SET quoted_text=#{quote},recent_messages=CAST(#{recent} AS jsonb),
                recent_message_ids=ARRAY(
                    SELECT line->>'id' FROM jsonb_array_elements(CAST(#{recent} AS jsonb)) line
                    WHERE line->>'threadId'=thread_id AND line->>'id' IS NOT NULL)
            WHERE id=#{id}
            """)
    void saveBackground(UUID id, String quote, String recent);

    record ReadMessage(String threadId, String messageId) {}

    // model_step on user input is assigned on model acceptance. A worker only receives
    // its event, not the answering turn's discussion. A tool must reach a later request.
    @Select("""
            WITH events AS (
                SELECT e.id,e.thread_id,e.message_id,e.recent_message_ids,e.turn_id,e.private_turn_id
                FROM channel_event e JOIN channel_route c ON c.id=e.connection_id
                WHERE c.owner_id=#{owner} AND c.id=#{connection}
            )
            SELECT e.thread_id, unnest(array_prepend(e.message_id, e.recent_message_ids)) AS message_id
            FROM events e LEFT JOIN channel_owner_origin o ON o.event_id=e.id AND o.initial
            JOIN conversation_message m ON m.turn_id IN (e.turn_id,e.private_turn_id,o.turn_id)
                AND m.client_message_id=e.id AND m.role='user' AND m.model_step IS NOT NULL
            UNION
            SELECT e.thread_id,e.message_id FROM events e JOIN channel_delivery d ON d.event_id=e.id
            JOIN delegated_work_input w ON w.work_id=d.work_id AND w.source='channel' AND w.source_id=e.id::text
            JOIN conversation_message m ON m.turn_id=w.turn_id AND m.id=w.message_id
                AND m.role='user' AND m.model_step IS NOT NULL
            UNION
            SELECT s.thread_id,s.message_id FROM channel_read_source s JOIN channel_read r USING (operation_id)
            JOIN channel_route c ON c.id=r.connection_id
            JOIN conversation_tool_call t ON t.turn_id=r.turn_id AND t.operation_id=r.operation_id
            WHERE c.owner_id=#{owner} AND c.id=#{connection} AND t.state='SUCCEEDED' AND EXISTS (
                SELECT FROM conversation_model_call mc WHERE mc.turn_id=r.turn_id AND mc.accepted_at IS NOT NULL
                  AND jsonb_exists(mc.tool_result_ids,r.operation_id::text))
            """)
    List<ReadMessage> agentReads(String owner, UUID connection);

    @Select("""
            SELECT EXISTS (
                SELECT FROM channel_activity a
                LEFT JOIN channel_owner_origin o ON o.event_id=a.id
                JOIN conversation_turn t ON t.id=coalesce(o.turn_id,a.turn) AND t.state='RUNNING'
                WHERE a.owner_id=#{owner} AND a.thread_id=#{thread} AND a.reply_allowed
                  AND ((o.turn_id IS NULL AND a.decision IS NULL)
                    OR (a.decision='OWNER' AND EXISTS (
                        SELECT FROM channel_owner_entry x WHERE x.turn_id=t.id AND x.allowed)))
                  AND EXISTS (SELECT FROM conversation_model_call mc WHERE mc.turn_id=t.id AND mc.accepted_at IS NOT NULL)
            )
            """)
    boolean typing(String owner, UUID thread);

    @Select("""
            SELECT jsonb_strip_nulls(jsonb_build_object('mentionsYou', i.trigger_kind='MENTION',
                'quote', i.quoted_text, 'recent', i.recent_messages))::text
            FROM channel_event i JOIN channel_route c ON c.id=i.connection_id
            JOIN channel_activity a ON a.id=i.id
            WHERE a.reply_allowed AND (i.quoted_text IS NOT NULL OR i.recent_messages IS NOT NULL)
              AND (i.turn_id=#{turn} OR i.id=(SELECT event_id FROM channel_owner_origin WHERE turn_id=#{turn}))
            """)
    Optional<String> background(UUID turn);

    // Incoming IDs are local to the thread. Reply receipts carry the platform server ID.
    @Select("""
            SELECT r.key FROM jsonb_each_text(CAST(#{references} AS jsonb)) r
            WHERE EXISTS (
                SELECT FROM channel_event e JOIN channel_owner_origin o ON o.event_id=e.id
                WHERE e.connection_id=#{connection} AND e.thread_id=#{thread}
                  AND (e.message_id=r.key OR e.server_id=r.value))
            """)
    List<String> ownerExchangeMessages(UUID connection, String thread, String references);

    @Select("SELECT channel_owner_ingress(#{turn})")
    boolean ownerIngress(UUID turn);

    record ToolStatus(int step,String tool,String state,String status) {}

    // Only for a turn resolved by the owner-scoped activity query or the failure handler.
    @Select("""
            SELECT step, CASE WHEN starts_with(tool,'connector_op_') THEN 'connector_call' ELSE tool END AS tool,
                   state, CASE WHEN receipt->>'status' IN ('REVIEW','PENDING','FAILED','CONFLICT','UNKNOWN','RETURNED')
                               THEN receipt->>'status' END AS status
            FROM conversation_tool_call WHERE turn_id=#{turn} AND state<>'PROPOSED'
            ORDER BY step,batch_index
            """)
    List<ToolStatus> toolStatuses(UUID turn);

    @Select("SELECT NOT EXISTS(SELECT FROM channel_history_invalid WHERE worker_id=#{worker})")
    boolean readingCurrent(UUID worker);

    @Select("""
            SELECT EXISTS(SELECT FROM channel_owner_entry u
                LEFT JOIN channel_owner_origin o ON o.turn_id=u.turn_id
                JOIN channel_event e ON e.turn_id=u.turn_id OR e.private_turn_id=u.turn_id OR e.id=o.event_id
                JOIN channel_route c ON c.id=e.connection_id AND c.owner_id=e.owner_id
                WHERE u.turn_id=#{turn} AND u.allowed)
            """)
    boolean ownerTurnAllowed(UUID turn);

    @Select("SELECT EXISTS(SELECT FROM channel_owner_request WHERE turn_id=#{turn} AND private_turn_id IS NULL)")
    boolean ownerRequestAllowed(UUID turn);

    default boolean ownerFollowUp(Inbound event) {
        return event.verifiedOwner() && !event.ownerAddressed() && event.trigger()==Trigger.FOLLOW_UP
                && event.decision()==null && ownerRequestAllowed(event.turnId());
    }

    default boolean canDelegate(UUID turn) {
        return turn(turn).filter(this::ownerFollowUp).isPresent();
    }

    // An ordinary follow-up can see progress, never the target, submitted text or personal tool output.
    @Select("""
            SELECT t.state AS request_state,prev.send_state AS reply_state,n.state AS delivery_state,
                (SELECT r.state FROM conversation_tool_call r WHERE r.turn_id=t.id AND r.tool='read_channel'
                 ORDER BY r.step DESC,r.batch_index DESC LIMIT 1) AS last_read_state
            FROM channel_event current_event JOIN channel_owner_request allowed ON allowed.id=current_event.id
            JOIN channel_event prev ON prev.connection_id=current_event.connection_id
              AND prev.thread_id=current_event.thread_id AND prev.sender_id=current_event.sender_id
              AND prev.grant_version=current_event.grant_version AND prev.received_at<current_event.received_at
            JOIN channel_owner_request earlier ON earlier.id=prev.id
            JOIN channel_owner_origin o ON o.event_id=prev.id AND o.initial
            JOIN conversation_turn t ON t.id=o.turn_id
            LEFT JOIN conversation_notice n ON n.source_turn=t.id AND n.composition->>'reportToOrigin'='true'
            WHERE current_event.id=#{event} AND current_event.verified_owner AND current_event.trigger_kind='FOLLOW_UP'
              AND channel_reply_memory_current(t.id)
            ORDER BY prev.received_at DESC,n.created_at DESC LIMIT 1
            """)
    Optional<OwnerProgress> priorOwnerProgress(UUID event);
    record OwnerProgress(String requestState,String replyState,String deliveryState,String lastReadState) {}

    String OWNER_EXECUTION = "SELECT turn_id FROM channel_owner_origin WHERE event_id=#{event} AND initial";

    @Select(OWNER_EXECUTION)
    Optional<UUID> ownerExecution(UUID event);

    // A routed reply can have a different execution turn from the inbound event.
    @Select("SELECT EXISTS (SELECT FROM channel_active_turn live WHERE live.id=coalesce(("
            + OWNER_EXECUTION + "),#{privateTurn},#{turn}) AND channel_reply_memory_current(live.id))")
    boolean eventMemoryCurrent(UUID event, UUID privateTurn, UUID turn);

    @Select("SELECT initial FROM channel_owner_origin WHERE turn_id=#{turn}")
    Optional<Boolean> originRoute(UUID turn);

    @Select("""
            SELECT r.origin FROM channel_owner_origin o JOIN channel_owner_request r ON r.id=o.event_id
            WHERE o.turn_id=#{turn}
            """)
    Optional<UUID> groupOrigin(UUID turn);

    enum WorkAudience { GROUP, PRIVATE }

    @Select("""
            SELECT CASE
                WHEN EXISTS (SELECT FROM channel_work_origin WHERE work_id=#{work}) THEN 'GROUP'
                WHEN work_channel_current(#{work}) THEN 'PRIVATE'
            END
            """)
    Optional<WorkAudience> workAudience(UUID work);

    @Select("""
            SELECT earlier.decision_text FROM channel_owner_origin o JOIN channel_event i ON i.id=o.event_id
            CROSS JOIN LATERAL (
                SELECT e.* FROM channel_event e WHERE e.connection_id=i.connection_id AND e.thread_id=i.thread_id
                  AND e.received_at<i.received_at AND e.send_state='ACCEPTED'
                ORDER BY e.received_at DESC LIMIT 1
            ) earlier
            WHERE o.turn_id=#{turn} AND earlier.grant_version=i.grant_version
              AND earlier.decision='REPLY' AND earlier.decision_text IS NOT NULL
              AND channel_reply_memory_current(earlier.turn_id)
              AND NOT EXISTS (SELECT FROM channel_source_change s WHERE s.connection_id=i.connection_id
                  AND s.thread_id=i.thread_id AND s.message_id IN (earlier.message_id,earlier.server_id,earlier.reference_server_id))
            """)
    Optional<String> lastGroupReply(UUID turn);

    @Insert("""
            INSERT INTO channel_owner_origin(turn_id,event_id,initial)
            SELECT #{next},id,true FROM channel_owner_request WHERE turn_id=#{turn} AND private_turn_id IS NULL
            """)
    int bindOrigin(UUID turn, UUID next);

    @Insert("""
            INSERT INTO channel_owner_origin(turn_id,event_id,initial)
            SELECT #{next},event_id,false FROM channel_owner_origin WHERE turn_id=#{source}
            """)
    int inheritOrigin(UUID source, UUID next);

    @Update("""
            UPDATE channel_event e SET decision_text=#{text},send_state='QUEUED',decision_at=now()
            FROM channel_owner_origin o WHERE o.turn_id=#{turn} AND o.initial AND o.event_id=e.id
              AND e.decision='OWNER' AND e.send_state IS NULL
              AND EXISTS(SELECT FROM channel_owner_request r WHERE r.id=e.id)
            """)
    int queueGroupReply(UUID turn, String text);

    @Update("""
            UPDATE channel_event e SET decision=coalesce(e.decision,'FAILURE'), decision_text=#{text},
                send_state='QUEUED',decision_at=now()
            WHERE e.send_state IS NULL AND ((e.turn_id=#{turn} AND e.owner_turn AND e.decision IS NULL)
              OR (e.decision='OWNER' AND e.id=(SELECT event_id FROM channel_owner_origin WHERE turn_id=#{turn} AND initial)))
              AND EXISTS(SELECT FROM channel_owner_entry u WHERE u.turn_id=#{turn} AND u.allowed)
            """)
    int queueFailure(UUID turn, String text);

    @Insert("""
            INSERT INTO channel_work_notice(id,owner_id,thread_id,grant_version,source_turn_id,connection_id,origin_event,reply_id)
            SELECT m.id,e.owner_id,e.thread_id,e.grant_version,o.turn_id,e.connection_id,e.id,m.id
            FROM channel_owner_origin o JOIN channel_event e ON e.id=o.event_id
            JOIN conversation_message m ON m.turn_id=o.turn_id AND m.id=#{reply} AND m.role='assistant'
            WHERE o.turn_id=#{turn} AND NOT o.initial AND EXISTS(SELECT FROM channel_owner_request r WHERE r.id=e.id)
            ON CONFLICT DO NOTHING
            """)
    int queueFollowUp(UUID turn, UUID reply);

    @Select("SELECT EXISTS(SELECT FROM channel_event WHERE private_turn_id=#{turn}) OR EXISTS(SELECT FROM channel_owner_origin WHERE turn_id=#{turn})")
    boolean privateContinuation(UUID turn);

    @Select("SELECT origin FROM channel_owner_request WHERE private_turn_id=#{turn}")
    Optional<UUID> privateOrigin(UUID turn);

    @Update("""
            UPDATE channel_event SET private_reply_id=#{reply},send_state='QUEUED',decision_at=now()
            WHERE private_turn_id=#{turn} AND decision='PRIVATE' AND send_state IS NULL
              AND EXISTS(SELECT FROM channel_owner_request WHERE private_turn_id=#{turn})
              AND EXISTS(SELECT FROM conversation_message WHERE id=#{reply} AND turn_id=#{turn} AND role='assistant')
            """)
    int queuePrivateReply(UUID turn, UUID reply);

    @Select("""
            SELECT m.text FROM channel_event i JOIN conversation_message m
                ON i.private_reply_id=m.id AND m.turn_id=i.private_turn_id
            WHERE i.id=#{id} AND i.send_state='QUEUED' AND m.role='assistant'
            """)
    Optional<String> privateReply(UUID id);

    @Select("""
            SELECT r.share::text FROM channel_event e JOIN channel_current_reception r
              ON r.operation=e.reception_id AND r.connection_id=e.connection_id AND r.thread_id=e.thread_id
            WHERE e.turn_id=#{turn}
            """)
    Optional<String> reception(UUID turn);

    @Select("SELECT channel_limited_contact(#{turn})")
    boolean limitedContact(UUID turn);

    @Select("SELECT channel_group_memory_feed(#{turn}) WHERE NOT channel_limited_contact(#{turn})")
    Optional<UUID> groupMemoryFeed(UUID turn);

    // The connection is locked. Use the actual source, including its original
    // timestamp, even when there is no consumer in the conversation runtime.
    @Select(value="""
        WITH source AS (
            SELECT * FROM channel_memory_scope h
            WHERE h.connection_id=#{c.id} AND h.owner_id=#{c.ownerId} AND h.version=#{c.version}
              AND h.thread_id=#{thread} AND #{at}>=CASE WHEN #{ordinary} THEN h.observed_since ELSE h.reception_since END
              AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=h.connection_id
                  AND x.thread_id=h.thread_id AND (x.message_id=#{message} OR (#{server}<>'' AND x.message_id=#{server})))
        ), created AS (
            INSERT INTO memory_social_feed(id,owner_id,application,account_key,channel_key,matter_id,matter_label)
            SELECT gen_random_uuid(),owner_id,application,account_id,thread_id,conversation_id,title FROM source
            ON CONFLICT DO NOTHING RETURNING id
        )
        SELECT id FROM created UNION ALL
        SELECT f.id FROM source s JOIN memory_social_feed f ON f.owner_id=s.owner_id AND f.application=s.application
            AND f.account_key=s.account_id AND f.channel_key=s.thread_id AND f.matter_id=s.conversation_id AND f.active
        WHERE NOT EXISTS (SELECT FROM memory_social_event e WHERE e.feed_id=f.id AND e.external_message=#{message})
        """,affectData=true)
    Optional<UUID> registerObservation(Connection c, String thread, String message, String server, OffsetDateTime at, boolean ordinary);

    @Insert("""
        INSERT INTO memory_source_exclusion(owner_id,source_id,scope,operation_id,revoked_at)
        SELECT f.owner_id,e.id,'SOURCE',gen_random_uuid(),now()
        FROM channel_resource h JOIN channel_connection c ON c.id=h.connection_id
        JOIN memory_social_feed f ON f.matter_id=h.conversation_id AND f.owner_id=h.owner_id
            AND f.application=c.application AND f.account_key=c.account_id AND f.channel_key=h.thread_id
        JOIN memory_social_event e ON e.feed_id=f.id
        WHERE h.connection_id=#{connection} AND h.thread_id=#{thread}
          AND (#{id}='' OR e.external_message=#{id} OR e.channel_input->>'server'=#{id})
        ON CONFLICT DO NOTHING
        """)
    int withdrawObservation(UUID connection, String thread, String id);

    @Select("""
        SELECT EXISTS (SELECT FROM channel_event WHERE connection_id=#{c.id} AND thread_id=#{thread} AND message_id=#{message})
            OR EXISTS (SELECT FROM memory_social_feed f JOIN memory_social_event e ON e.feed_id=f.id
                       WHERE f.owner_id=#{c.ownerId} AND f.application=#{c.application} AND f.account_key=#{c.accountId}
                         AND f.channel_key=#{thread} AND e.external_message=#{message})
        """)
    boolean received(Connection c,String thread,String message);

    record Speech(String owner, UUID feed, String speaker, String text, OffsetDateTime at, String input) {}
    // Only public, accepted replies to the very same authorized source. Preserve
    // the admission route even if the user has since selected a different model.
    @Select("""
        SELECT c.owner_id,f.id,c.own_username,e.decision_text,e.checked_at,
           ((m.channel_input - 'mentions') || jsonb_build_object('owner',false,'assistant',true,'server',e.server_id,'name','LinkMind'))::text
        FROM channel_event e JOIN channel_route c ON c.id=e.connection_id AND c.version=e.grant_version
        JOIN memory_social_feed f ON f.owner_id=c.owner_id AND f.application=c.application
            AND f.account_key=c.account_id AND f.channel_key=e.thread_id
        JOIN memory_social_event m ON m.feed_id=f.id AND m.external_message=e.message_id
        JOIN memory_reference_source s ON s.source_id=m.id AND s.owner_id=f.owner_id
        WHERE e.id=#{id} AND m.channel_input IS NOT NULL AND e.send_state='ACCEPTED'
          AND e.decision IN ('REPLY','OWNER') AND e.private_turn_id IS NULL AND NOT e.owner_turn
          AND e.server_id IS NOT NULL AND length(trim(e.decision_text)) BETWEEN 1 AND 20000
          AND NOT EXISTS(SELECT FROM channel_source_change x WHERE x.connection_id=c.id
                         AND x.thread_id=e.thread_id AND x.message_id=e.server_id)
        """)
    Optional<Speech> acceptedSpeech(UUID id);

    @Select("SELECT channel_reply_memory_current(#{turn})")
    boolean replyMemoryCurrent(UUID turn);

    @Select("""
        SELECT jsonb_build_object('thread',h.conversation_id,'message',e.message_id,
            'historyAllowed',h.history_allowed OR (c.archive_read AND (e.owner_turn OR e.turn_id<>#{turn})),
            'mediaRead',c.media_read)::text
        FROM channel_event e JOIN channel_thread h USING(connection_id,thread_id)
        JOIN channel_route c ON c.id=e.connection_id
        WHERE e.turn_id=#{turn} OR e.id=(SELECT event_id FROM channel_owner_origin WHERE turn_id=#{turn})
        """)
    Optional<String> mediaOrigin(UUID turn);

    @Select(INBOUND + " AND turn_id=#{turn}")
    Optional<Inbound> turn(UUID turn);

    @Select(INBOUND + " AND owner_id=#{owner} AND connection_id=#{connection} AND thread_id=#{thread} AND message_id=#{message}")
    Optional<Inbound> message(String owner, UUID connection, String thread, String message);

    @Select(INBOUND + " AND owner_id=#{owner} AND id=#{id} FOR UPDATE")
    Optional<Inbound> lockInbound(String owner, UUID id);

    @Select("""
            <script>
            SELECT input.work_id, log.id, log.thread_id, log.thread_title FROM (VALUES
                <foreach collection="turns" index="work" item="turn" separator=",">(#{work},#{turn})</foreach>
            ) requested(work_id,turn_id)
            JOIN delegated_work_input input USING (work_id,turn_id)
            JOIN channel_activity log ON log.id=CASE WHEN input.source='channel' THEN input.source_id::uuid END
            JOIN channel_delivery d ON d.event_id=log.id AND d.work_id=input.work_id
            WHERE input.source='channel' AND work_event_readable(input.work_id,log.id)
            ORDER BY input.work_id, log.received_at DESC, log.id DESC
            </script>
            """)
    List<WatchEvent> watchEvents(@Param("turns") Map<UUID, UUID> turns);

    @Select("SELECT count(*) FROM channel_open_question WHERE owner_id=#{owner}")
    long actionableQuestions(String owner);

    // Expose only pending decisions that predate this *private* human request.
    // An owner command from a group also runs on MAIN, with a different audience.
    record Question(UUID turn, String conversation, String audience, String application, String request, String question) {}

    @Select("""
            SELECT a.turn,a.thread_title,a.thread_kind,a.application,left(a.text,500),a.decision_text
            FROM channel_open_question a JOIN channel_event e ON e.id=a.id
            JOIN conversation_turn t ON t.id=#{turn} AND t.entry='MAIN'
            JOIN conversation m ON m.id=t.conversation_id AND m.owner_id=a.owner_id
            WHERE a.owner_id=#{owner}
              AND NOT EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=t.id AND NOT u.allowed)
              AND e.decision_at<=t.created_at
              AND NOT EXISTS (SELECT FROM channel_owner_origin o WHERE o.turn_id=t.id)
              AND NOT EXISTS (SELECT FROM channel_event p WHERE p.private_turn_id=t.id)
              AND EXISTS (SELECT FROM conversation_message u WHERE u.turn_id=t.id AND u.role='user'
                  AND NOT EXISTS (SELECT FROM delegated_work_message d WHERE d.id=u.client_message_id)
                  AND NOT EXISTS (SELECT FROM connector_operation r WHERE r.receipt_turn=u.turn_id AND r.id=u.client_message_id))
            ORDER BY a.received_at DESC LIMIT 6
            """)
    List<Question> questions(String owner, UUID turn);

    @Select("""
            SELECT EXISTS (
                SELECT FROM conversation_message u
                WHERE u.turn_id=#{turn} AND u.role='user' AND strpos(u.text,#{excerpt})>0
                  AND NOT EXISTS (SELECT FROM delegated_work_message d WHERE d.id=u.client_message_id)
                  AND NOT EXISTS (SELECT FROM connector_operation r WHERE r.receipt_turn=u.turn_id AND r.id=u.client_message_id))
            """)
    boolean ownerProvided(UUID turn, String excerpt);

    @Select("""
            SELECT left(q.text,500) FROM channel_event e JOIN channel_event q
              ON q.connection_id=e.connection_id AND q.thread_id=e.thread_id
                AND q.reply_subscription_id IS NOT DISTINCT FROM e.reply_subscription_id
            JOIN channel_open_question a ON a.id=q.id
            WHERE e.turn_id=#{turn}
            ORDER BY q.received_at DESC LIMIT 6
            """)
    List<String> pendingRequests(UUID turn);

    @Select("""
            SELECT EXISTS (SELECT FROM channel_event q JOIN channel_open_question a ON a.id=q.id
              WHERE q.connection_id=#{event.connectionId} AND q.thread_id=#{event.threadId}
                AND q.reply_subscription_id IS NOT DISTINCT FROM #{event.watchId}
                AND q.decision_text=#{question})
            """)
    boolean pendingQuestion(Inbound event,String question);

    @Update("""
            UPDATE channel_work_notice SET state='CANCELLED'
            WHERE question_event=#{event} AND source_turn_id=#{turn} AND state='QUEUED'
            """)
    void cancelQuestion(UUID event, UUID turn);

    @Select("SELECT reply_allowed FROM channel_activity WHERE id=#{id}")
    boolean replyAllowed(UUID id);

    default boolean mayReply(Inbound event) {
        if (!replyAllowed(event.id())) return false;
        if (event.trigger()==Trigger.FOLLOW_UP)
            return continuation(event.ownerId(),event.connectionId(),event.threadId(),event.referenceServerId()).isPresent();
        return event.referenceServerId()==null || sentToGroup(event.ownerId(),event.connectionId(),event.threadId(),event.referenceServerId());
    }

    // Cheap prefilter only. The actual prompt query verifies the live grant, delivery and actor.
    @Select("""
            SELECT EXISTS (SELECT FROM connector_operation o
              LEFT JOIN channel_owner_origin g ON g.turn_id=o.source_turn AND g.initial
              JOIN channel_event e ON e.id=g.event_id OR (e.owner_turn AND e.turn_id=o.source_turn)
              WHERE o.owner_id=#{owner} AND o.kind='CALL' AND o.state='PENDING'
                AND e.connection_id=#{connection} AND e.thread_id=#{thread} AND e.sender_id=#{sender})
            """)
    boolean hasPrompt(String owner,UUID connection,String thread,String sender);

    record Prompt(UUID id,OffsetDateTime version) {}

    @Select("""
            SELECT id,changed_at FROM connector_channel_prompt
            WHERE owner_id=#{owner} AND connection_id=#{connection} AND thread_id=#{thread} AND sender_id=#{sender}
              AND (CAST(#{reference} AS text) IS NULL OR server_id=#{reference})
              AND checked_at<=#{sent}
            """)
    List<Prompt> prompts(String owner,UUID connection,String thread,String sender,String reference,OffsetDateTime sent);

    // Advance only across this exact inbound message. Never absorb an intervening Web or other channel instruction.
    @Update("""
            UPDATE connector_operation o SET review_turn=#{turn},review_version=o.changed_at,cutoff=m.sequence
            FROM conversation_message m JOIN channel_owner_entry u ON u.turn_id=m.turn_id AND u.allowed
            WHERE o.id=#{prompt.id} AND o.state='PENDING' AND o.changed_at=#{prompt.version}
              AND m.turn_id=#{turn} AND m.role='user' AND m.conversation_id=o.conversation_id
              AND NOT EXISTS (SELECT FROM conversation_message x WHERE x.conversation_id=o.conversation_id
                AND x.role='user' AND x.sequence>o.cutoff AND x.sequence<>m.sequence
                AND NOT EXISTS (SELECT FROM connector_operation r WHERE r.receipt_turn=x.turn_id AND r.id=x.client_message_id))
            """)
    int bindReview(Prompt prompt,UUID turn);

    @Select("""
            SELECT coalesce(g.review_action,'pending') FROM channel_owner_origin g JOIN channel_event e ON e.id=g.event_id
              WHERE g.turn_id=#{turn} AND g.initial AND e.review_only
            """)
    Optional<String> reviewState(UUID turn);

    @Select("""
            SELECT EXISTS(SELECT FROM channel_event WHERE connection_id=#{connection} AND thread_id=#{thread}
                    AND message_id=#{message} AND review_only)
            """)
    boolean reviewEvent(UUID connection,String thread,String message);

    @Insert("""
            INSERT INTO channel_event(id, owner_id, thread_id, message_id, sender_id, turn_id, grant_version, text,
                owner_turn, reply_work_id, reply_subscription_id, owner_addressed, connection_id,trigger_kind,reference_server_id,review_only,verified_owner,image_cursor,attachment_cursor,reception_id)
            VALUES (#{event.id}, #{event.ownerId}, #{event.threadId}, #{event.messageId}, #{event.senderId}, #{event.turnId}, #{event.grantVersion}, #{event.text},
                #{event.ownerTurn}, #{event.workId}, #{event.watchId}, #{event.ownerAddressed}, #{event.connectionId},
                #{event.trigger},#{event.referenceServerId},#{reviewOnly},#{event.verifiedOwner},#{imageCursor},#{attachmentCursor},
                (SELECT operation FROM channel_current_reception WHERE connection_id=#{event.connectionId} AND thread_id=#{event.threadId}
                 AND NOT #{event.ownerTurn}))
            """)
    void admit(Inbound event, boolean reviewOnly, Long imageCursor, Long attachmentCursor);

    @Update("""
            UPDATE channel_event SET decision=#{decision}, decision_text=#{text}, decision_at=now(),
                recent_messages=CASE WHEN #{decision} NOT IN ('IGNORE','ACK','FAILURE') THEN recent_messages END,
                quoted_text=CASE WHEN #{decision} NOT IN ('IGNORE','ACK','FAILURE') THEN quoted_text END,
                send_state=CASE WHEN #{decision}='REPLY' THEN 'QUEUED' ELSE NULL END
            WHERE id=#{id} AND decision IS NULL
            """)
    int decide(UUID id, String decision, String text);

    @Update("""
            UPDATE channel_event SET turn_id=#{turn}, decision=NULL, decision_text=NULL,owner_addressed=false,verified_owner=false
            WHERE id=#{id} AND decision='ASK'
            """)
    void continueQuestion(UUID id, UUID turn);

    @Update("UPDATE channel_event SET send_state='CANCELLED',recent_messages=NULL,quoted_text=NULL WHERE id=#{id} AND decision='ASK'")
    void dismissQuestion(UUID id);

    @Select(INBOUND + """
            AND owner_id=#{ownerId} AND connection_id=#{id} AND send_state='QUEUED'
            AND id IN (SELECT operation FROM channel_outbox_head WHERE connection_id=#{id})
            ORDER BY checked_at NULLS FIRST, decision_at, id LIMIT 10
            """)
    List<Inbound> queued(Connection connection);

    @Select("SELECT EXISTS(SELECT FROM channel_outbox_head WHERE connection_id=#{connection} AND operation=#{operation})")
    boolean outboxHead(UUID connection, UUID operation);

    @Select(INBOUND + """
            AND owner_id=#{ownerId} AND connection_id=#{id} AND send_state IN ('DISPATCHED','UNKNOWN')
              AND (send_state='DISPATCHED' OR NOT EXISTS (SELECT FROM channel_voice_part p
                   WHERE p.operation_id=channel_event.id AND p.state<>'ACCEPTED' AND p.started_at<now()-interval '2 minutes'))
              AND (checked_at IS NULL OR checked_at < now()-CASE
                   WHEN decision_at < now()-interval '1 hour' THEN interval '5 minutes' ELSE interval '10 seconds' END)
            ORDER BY checked_at NULLS FIRST, decision_at, id LIMIT 10
            """)
    List<Inbound> unsettled(Connection connection);

    @Update("UPDATE channel_event SET checked_at=now() WHERE id=#{id} AND send_state=#{state}")
    int checkReply(UUID id, String state);

    @Update("""
            UPDATE channel_event SET send_state='DISPATCHED', recent_messages=NULL, quoted_text=NULL, checked_at=now(),
                quote_digest=CASE WHEN verified_owner AND decision='OWNER'
                    THEN encode(sha256(convert_to(quoted_text,'UTF8')),'hex') END
            WHERE id=#{id} AND connection_id=#{c.id} AND grant_version=#{c.version} AND send_state='QUEUED'
            """)
    int claimReply(UUID id, Connection c);

    @Update("""
            UPDATE channel_event SET send_state=#{state}, recent_messages=NULL, quoted_text=NULL
            WHERE id=#{id} AND send_state='QUEUED' AND #{state} IN ('CANCELLED','FAILED')
            """)
    void stopQueuedReply(UUID id, String state);

    @Update("""
            UPDATE channel_event SET send_state=#{state}, send_id=coalesce(send_id,#{sendId}),
                server_id=coalesce(#{serverId},server_id), checked_at=now(),
                send_detail=CASE WHEN #{state}='ACCEPTED' THEN CAST(#{detail} AS text) ELSE coalesce(CAST(#{detail} AS text),send_detail) END
            WHERE id=#{id} AND send_state IN ('DISPATCHED','UNKNOWN')
              AND (send_id IS NULL OR CAST(#{sendId} AS text) IS NULL OR send_id=#{sendId})
            """)
    int recordSend(UUID id, String state, String sendId, String serverId,String detail);

    default int sendState(UUID id,String state,String sendId,String serverId) {
        return recordSend(id,state,sendId,serverId,null);
    }

    @Insert("""
            INSERT INTO channel_work_destination(work_id,connection_id,thread_id,subject_id,grant_version,origin_event)
            SELECT work_id,connection_id,thread_id,subject_id,grant_version,origin_event
            FROM (SELECT *, count(*) OVER () AS candidates FROM channel_work_target WHERE work_id=#{work}) target
            WHERE candidates=1
            """)
    int bindWorkDestination(UUID work);

    @Update("UPDATE channel_event SET sender_verified=true WHERE id=#{event}")
    void verifySender(UUID event);

    @Select("""
            SELECT work_sources_current(#{work}) AND
                (EXISTS(SELECT FROM delegated_work WHERE id=#{work} AND destination_kind='OWNER_WEB')
                OR work_channel_current(#{work}))
            """)
    boolean workDestinationCurrent(UUID work);

    @Insert("""
            INSERT INTO channel_work_notice(id, owner_id, thread_id, grant_version, source_turn_id, connection_id,work_message_id,origin_event)
            SELECT d.id,b.owner_id,b.thread_id,b.grant_version,coalesce(#{turn},origin.turn_id),b.connection_id,d.id,b.origin_event
            FROM delegated_work_message d JOIN channel_current_work_destination b ON b.work_id=d.work_id
            JOIN work_authorized w ON w.id=d.work_id AND w.owner_id=b.owner_id
            JOIN conversation_message origin ON origin.id=w.origin_message_id AND origin.conversation_id=w.origin_conversation_id
            WHERE d.id=#{id} AND (CAST(#{turn} AS uuid) IS NOT NULL OR EXISTS (
                SELECT FROM work_schedule_run r JOIN work_schedule s ON s.work_id=r.work_id
                WHERE r.id=d.id AND r.work_id=w.id AND r.revision=s.revision AND s.fixed_text IS NOT NULL))
            ON CONFLICT (id) DO NOTHING
            """)
    void queueWorkNotice(UUID id, UUID turn);

    // The event supplies both the source binding and audience. No model-supplied route.
    @Insert("""
            INSERT INTO channel_work_notice(id,owner_id,thread_id,grant_version,source_turn_id,connection_id,
                origin_event,delivery_id,delivery_state,delivery_text)
            SELECT gen_random_uuid(),owner_id,thread_id,grant_version,source_turn,connection_id,
                event_id,id,state,#{text} FROM channel_delivery_origin WHERE id=#{id}
            ON CONFLICT (delivery_id,delivery_state) DO NOTHING
            """)
    int queueDeliveryReport(UUID id,String text);

    @Select("""
            SELECT n.id,n.thread_id,coalesce(n.delivery_text,m.text,
                   CASE WHEN s.work_id IS NOT NULL AND d.kind='RESULT' THEN d.text END,w.title || E'\\n' || d.text,
                     '「' || q.thread_title || '」' || q.decision_text) AS text,n.state,
                   e.message_id,e.sender_id,e.text AS original,n.question_event,n.connection_id,n.send_id,n.source_turn_id,n.question_route
            FROM channel_work_notice n LEFT JOIN delegated_work_message d ON d.id=n.work_message_id
            LEFT JOIN delegated_work w ON w.id=d.work_id
            LEFT JOIN work_schedule s ON s.work_id=w.id
            LEFT JOIN conversation_message m ON m.id=n.reply_id AND m.turn_id=n.source_turn_id
            LEFT JOIN channel_event e ON e.id=n.origin_event
            LEFT JOIN channel_activity q ON q.id=n.question_event AND q.turn=n.source_turn_id AND q.decision='ASK'
            WHERE n.owner_id=#{ownerId} AND n.connection_id=#{id}
              AND ((n.state='QUEUED' AND n.id IN (SELECT operation FROM channel_outbox_head WHERE connection_id=#{id}))
              OR (n.state IN ('DISPATCHED','UNKNOWN') AND (n.checked_at IS NULL OR n.checked_at < now()-CASE
                  WHEN n.created_at < now()-interval '1 hour' THEN interval '5 minutes' ELSE interval '10 seconds' END)
                  AND (n.state='DISPATCHED' OR NOT EXISTS (SELECT FROM channel_voice_part p
                       WHERE p.operation_id=n.id AND p.state<>'ACCEPTED' AND p.started_at<now()-interval '2 minutes'))))
            ORDER BY n.checked_at NULLS FIRST, n.created_at, n.id LIMIT 10
            """)
    List<WorkNotice> workNotices(Connection connection);

    @Update("UPDATE channel_work_notice SET checked_at=now() WHERE id=#{id} AND state=#{state}")
    int checkWorkNotice(UUID id, String state);

    String WORK_AUTHORITY = """
              AND c.id=n.connection_id AND c.id=#{connection} AND c.enabled AND c.version=n.grant_version
              AND l.connection_id=c.id AND l.subject_id IS NOT NULL
              AND ((n.origin_event IS NULL AND l.thread_id=n.thread_id)
                OR EXISTS (SELECT FROM channel_event e JOIN channel_owner_request r ON r.id=e.id
                    WHERE e.id=n.origin_event AND e.thread_id=n.thread_id AND e.connection_id=c.id))
              AND (CASE WHEN n.question_route IS NOT NULL THEN EXISTS (
                    SELECT FROM channel_private_question q JOIN channel_owner_destination d USING(owner_id)
                    WHERE d.connection_id=c.id AND d.thread_id=n.thread_id AND q.owner_id=n.owner_id
                      AND q.turn_id=n.source_turn_id AND q.question_event IS NOT DISTINCT FROM n.question_event
                      AND q.work_message_id IS NOT DISTINCT FROM n.work_message_id)
                ELSE EXISTS (SELECT FROM delegated_work_message d JOIN delegated_work w ON w.id=d.work_id
                    JOIN channel_current_work_destination b ON b.work_id=w.id
                    WHERE d.id=n.work_message_id AND b.owner_id=n.owner_id AND b.connection_id=n.connection_id
                      AND b.thread_id=n.thread_id AND b.grant_version=n.grant_version
                      AND b.origin_event IS NOT DISTINCT FROM n.origin_event
                      AND w.state NOT IN ('WITHDRAWN','PAUSED')
                      AND work_sources_current(w.id) AND work_inputs_current(n.source_turn_id)
                      AND NOT EXISTS(SELECT FROM work_schedule_run r WHERE r.id=d.id
                          AND (d.version<>w.version OR r.scheduled_for<=now()-interval '2 minutes'))
                      AND (d.kind<>'QUESTION' OR (w.state='WAITING' AND w.version=d.version
                        AND n.origin_event IS NULL AND c.can_initiate AND l.question_mode<>'MUTE')))
                OR EXISTS (SELECT FROM conversation_message m JOIN channel_owner_origin o ON o.turn_id=m.turn_id
                    WHERE m.id=n.reply_id AND m.turn_id=n.source_turn_id AND o.event_id=n.origin_event AND m.role='assistant')
                OR EXISTS (SELECT FROM channel_delivery_origin d
                    WHERE d.id=n.delivery_id AND d.state=n.delivery_state AND d.source_turn=n.source_turn_id
                      AND d.owner_id=n.owner_id AND d.connection_id=n.connection_id AND d.thread_id=n.thread_id
                      AND d.grant_version=n.grant_version AND d.event_id IS NOT DISTINCT FROM n.origin_event)
                OR EXISTS (SELECT FROM channel_activity q JOIN channel_thread d ON d.connection_id=c.id
                    AND d.thread_id=l.thread_id AND d.available AND d.kind='direct'
                    WHERE q.id=n.question_event AND q.owner_id=n.owner_id AND q.turn=n.source_turn_id
                      AND q.decision='ASK' AND q.reply_allowed AND c.can_initiate AND l.question_mode<>'MUTE') END)
              AND channel_reply_memory_current(n.source_turn_id)
            """;

    @Select("SELECT EXISTS(SELECT FROM channel_work_notice n, channel_route c, channel_owner_link l "
            + "WHERE n.id=#{id} AND n.state IN ('QUEUED','DISPATCHED','UNKNOWN') " + WORK_AUTHORITY + ")")
    boolean workNoticeCurrent(UUID id, UUID connection);

    @Update("""
            UPDATE channel_work_notice n SET state='DISPATCHED', checked_at=now()
            FROM channel_route c, channel_owner_link l
            WHERE n.id=#{id} AND n.state='QUEUED'
            """ + WORK_AUTHORITY)
    int claimWorkNotice(UUID id, UUID connection);

    @Update("""
            UPDATE channel_work_notice SET state=#{state}, send_id=coalesce(send_id,#{sendId}),
                server_id=coalesce(#{serverId},server_id), checked_at=now()
            WHERE id=#{id} AND state IN ('DISPATCHED','UNKNOWN')
              AND (send_id IS NULL OR CAST(#{sendId} AS text) IS NULL OR send_id=#{sendId})
            """)
    void workNoticeState(UUID id, String state, String sendId, String serverId);

    @Update("UPDATE channel_work_notice SET state='CANCELLED' WHERE id=#{id} AND connection_id=#{connection} AND state='QUEUED'")
    void cancelInvalidWorkNotice(UUID id, UUID connection);

    @Update("UPDATE channel_work_notice SET state='CANCELLED' WHERE connection_id=#{connection} AND state='QUEUED'")
    void cancelWorkNotices(UUID connection);

    @Update("""
            UPDATE channel_work_notice SET state=#{state}
            WHERE id=#{id} AND state='QUEUED' AND #{state} IN ('CANCELLED','FAILED')
            """)
    void stopQueuedWorkNotice(UUID id, String state);

    default void cancelQueuedWorkNotice(UUID id) {
        stopQueuedWorkNotice(id, "CANCELLED");
    }

    @Update("UPDATE channel_event SET reply_style=#{style} WHERE id=#{id} AND decision='REPLY' AND send_state='QUEUED'")
    void setStyle(UUID id, String style);

    @Select("SELECT reply_style FROM channel_event WHERE id=#{id}")
    String style(UUID id);

    record Attachment(UUID id, UUID connection, String source, String filename, long bytes, String sha256) {}

    @Insert("""
            INSERT INTO channel_attachment(id,connection_id,source_id,filename,byte_length,sha256)
            SELECT #{a.id},id,#{a.source},#{a.filename},#{a.bytes},#{a.sha256} FROM channel_route
            WHERE id=#{a.connection} AND enabled AND can_initiate AND version=#{version}
            ON CONFLICT (connection_id,source_id) DO NOTHING
            """)
    int rememberUpload(Attachment a, long version);

    @Select("""
            SELECT a.id,a.connection_id,a.source_id,a.filename,a.byte_length,a.sha256
            FROM channel_attachment a JOIN channel_route c ON c.id=a.connection_id
            WHERE c.owner_id=#{owner} AND c.enabled AND c.can_initiate AND a.id=#{id}
              AND a.connection_id=(SELECT connection_id FROM channel_thread WHERE conversation_id=#{target})
            """)
    Optional<Attachment> attachment(String owner, UUID target, UUID id);

    record Permissions(UUID connection, long version, boolean archiveRead, boolean receiveReplies,
                       boolean directSend, boolean recordMemory, boolean canInitiate, boolean mediaRead) {}

    @Select("SELECT id,version,archive_read,receive_replies,direct_send,record_memory,can_initiate,media_read FROM channel_route WHERE owner_id=#{owner} AND id=#{connection}")
    Optional<Permissions> permissions(String owner, UUID connection);

    @Update("""
            UPDATE channel_route SET archive_read=#{p.archiveRead},receive_replies=#{p.receiveReplies},
                media_read=#{p.mediaRead},can_initiate=#{p.canInitiate},direct_send=#{p.directSend} AND #{p.canInitiate},record_memory=#{p.recordMemory},
                record_memory_since=CASE WHEN NOT record_memory AND #{p.recordMemory} THEN now() ELSE record_memory_since END,
                version=version+1
            WHERE owner_id=#{owner} AND id=#{p.connection} AND version=#{p.version}
            """)
    int permissionsChange(String owner, Permissions p);

    record Access(UUID id, boolean history, boolean observeAll, Boolean ownerRequests, Boolean naturalReplies, Boolean observeMemory, Boolean explore) {}

    @Insert("""
        INSERT INTO memory_source_exclusion(owner_id,source_id,scope,operation_id,revoked_at)
        SELECT f.owner_id,e.id,'SOURCE',gen_random_uuid(),now()
        FROM memory_social_feed f JOIN memory_social_event e ON e.feed_id=f.id
        WHERE f.owner_id=#{owner} AND f.matter_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{ids} AS jsonb)))
          AND e.channel_input->>'observation' IS NOT NULL
        ON CONFLICT DO NOTHING
        """)
    int withdrawExploration(String owner,String ids);

    String ACCESS = "SELECT conversation_id,history_allowed,observe_all,owner_requests,natural_replies,observe_memory_since IS NOT NULL AS observe_memory,explore FROM channel_thread WHERE owner_id=#{owner}";
    @Select(ACCESS + " AND conversation_id=#{id}")
    Optional<Access> access(String owner, UUID id);

    String CHANGE_ACCESS = """
                explore=coalesce(#{a.explore,jdbcType=BOOLEAN},h.explore),
                history_allowed=coalesce(#{a.history,jdbcType=BOOLEAN},h.history_allowed),
                observe_all=coalesce(#{a.observeAll,jdbcType=BOOLEAN},h.observe_all),
                observe_memory_since=CASE WHEN coalesce(#{a.observeMemory,jdbcType=BOOLEAN},h.observe_memory_since IS NOT NULL)
                    THEN coalesce(h.observe_memory_since,now()) END,
                owner_requests=coalesce(#{a.ownerRequests,jdbcType=BOOLEAN},h.owner_requests),
                natural_replies=coalesce(#{a.naturalReplies,jdbcType=BOOLEAN},h.natural_replies)
            FROM channel_route c WHERE h.connection_id=c.id AND c.owner_id=#{owner} AND c.id=#{connection}
              AND (NOT coalesce(#{a.explore,jdbcType=BOOLEAN},false) OR h.kind='direct')
              AND (NOT (coalesce(#{a.observeMemory,jdbcType=BOOLEAN},false) OR coalesce(#{a.explore,jdbcType=BOOLEAN},false))
                OR (h.available AND NOT EXISTS (
                    SELECT FROM channel_owner_link l WHERE l.connection_id=c.id AND l.thread_id=h.thread_id)))
              AND (NOT coalesce(#{a.naturalReplies,jdbcType=BOOLEAN},false) OR (h.kind='group' AND h.available))
              AND (NOT coalesce(#{a.ownerRequests,jdbcType=BOOLEAN},false) OR (h.kind='group' AND h.available AND EXISTS (
                    SELECT FROM channel_owner_link l WHERE l.connection_id=c.id AND l.subject_id IS NOT NULL)))
            """;

    @Update("UPDATE channel_resource h SET " + CHANGE_ACCESS + " AND h.conversation_id=#{a.id}")
    int accessChange(String owner, UUID connection, Access a);

    // An omitted option compares as SQL NULL, so only explicitly changed values advance the grant.
    @Update("UPDATE channel_resource h SET " + CHANGE_ACCESS + SELECTED + """
              AND (h.history_allowed<>#{a.history,jdbcType=BOOLEAN} OR h.observe_all<>#{a.observeAll,jdbcType=BOOLEAN}
                OR h.explore<>#{a.explore,jdbcType=BOOLEAN} OR (h.observe_memory_since IS NOT NULL)<>#{a.observeMemory,jdbcType=BOOLEAN}
                OR h.owner_requests<>#{a.ownerRequests,jdbcType=BOOLEAN} OR h.natural_replies<>#{a.naturalReplies,jdbcType=BOOLEAN})
            """)
    int batchAccess(String owner, UUID connection, String ids, ChannelInbox.Batch a);

    @Select(ACCESS + " AND connection_id=#{connection} AND (history_allowed OR observe_all OR owner_requests OR natural_replies OR observe_memory_since IS NOT NULL OR explore)")
    List<Access> overrides(String owner, UUID connection);

    @Select("""
        SELECT EXISTS(SELECT FROM channel_resource r JOIN channel_route c ON c.id=r.connection_id
            WHERE r.owner_id=#{owner} AND r.connection_id=#{connection} AND r.thread_id=#{thread} AND r.available
              AND ((r.observe_all AND EXISTS(SELECT FROM work_active_subscription s WHERE s.conversation_id=r.conversation_id))
                    OR (r.observe_memory_since IS NOT NULL AND (r.kind='direct' OR c.record_memory))))
        """)
    boolean observing(String owner, UUID connection, String thread);

    @Select("""
            SELECT s.body FROM channel_thread h JOIN channel_group_speech s USING(connection_id,thread_id)
                WHERE h.owner_id=#{owner} AND h.connection_id=#{connection} AND h.kind='group' AND h.thread_id=#{thread} AND s.server_id=#{server}
                  AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=h.connection_id
                      AND x.thread_id=h.thread_id AND x.message_id=s.server_id)
            ORDER BY s.accepted_at DESC LIMIT 1
            """)
    Optional<String> groupSpeech(String owner, UUID connection, String thread, String server);

    default boolean sentToGroup(String owner, UUID connection, String thread, String server) {
        return groupSpeech(owner,connection,thread,server).isPresent();
    }

    // Only a completed decision ends the exchange. Older failed turns also recorded IGNORE.
    // Admitted events, including pending owner questions, stay bound to their original speech.
    @Select("""
            SELECT s.server_id
            FROM channel_thread h JOIN channel_route c ON c.id=h.connection_id
            CROSS JOIN LATERAL (
                SELECT p.* FROM channel_group_speech p WHERE p.connection_id=h.connection_id AND p.thread_id=h.thread_id
                  AND (CAST(#{reference} AS text) IS NULL OR p.server_id=#{reference})
                ORDER BY p.accepted_at DESC LIMIT 1
            ) s
            WHERE h.owner_id=#{owner} AND h.connection_id=#{connection} AND h.thread_id=#{thread} AND h.natural_replies AND h.available
              AND c.enabled AND c.receive_replies AND c.version=s.grant_version AND s.server_id IS NOT NULL
              AND (h.observe_all OR NOT EXISTS (SELECT FROM work_active_subscription w WHERE w.conversation_id=h.conversation_id))
              AND (CAST(#{reference} AS text) IS NOT NULL OR NOT EXISTS (
                  SELECT FROM channel_event e JOIN conversation_turn t ON t.id=e.turn_id
                  WHERE e.connection_id=h.connection_id AND e.thread_id=h.thread_id
                    AND e.decision='IGNORE' AND e.decision_at>=s.accepted_at
                    AND t.state='COMPLETED' AND t.reason='EXTERNAL_DECIDED'))
              AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=h.connection_id
                  AND x.thread_id=h.thread_id AND x.message_id=s.server_id)
              AND channel_reply_memory_current(s.source_turn)
            """)
    Optional<String> continuation(String owner, UUID connection, String thread, String reference);

    record WorkNotice(UUID id, String threadId, String text, String state, String messageId, String senderId, String original,
                      UUID questionEvent, UUID connectionId, String sendId, UUID sourceTurn, String questionRoute) {}

    record Connection(String ownerId, String accountId, String ownUsername, boolean enabled, long version,
                      long cursor, String provider, String model, String application, String label, UUID id) {}
    record Thread(String ownerId, String threadId, UUID conversationId, String title, String kind,
                  String guidance, UUID ownerConversationId, boolean available, OffsetDateTime lastObservedAt, long guidanceRevision, UUID connectionId) {}
    record OwnerLink(String threadId, String subjectId, String challengeThreadId, String challenge, OffsetDateTime expiresAt,String questionMode) {
        public boolean identifies(String subject) {
            return subjectId != null && subjectId.equals(subject);
        }
    }
    enum Trigger { DIRECT, MENTION, QUOTE, FOLLOW_UP, OBSERVE }
    record Inbound(UUID id, String ownerId, String threadId, String messageId, String senderId, UUID turnId,
                   long grantVersion, String text, String decision, String decisionText, OffsetDateTime decisionAt,
                   String sendState, String sendId, String serverId, OffsetDateTime checkedAt, boolean ownerTurn,
                   UUID workId, UUID watchId, boolean ownerAddressed, UUID privateTurnId, String privateThreadId,
                   Trigger trigger, String referenceServerId, String quoteDigest, UUID connectionId, boolean verifiedOwner) {
        public String destination() { return privateThreadId == null ? threadId : privateThreadId; }
    }
    record Watch(UUID id, UUID workId, UUID conversationId, String accountId, String replyScope) {}
    record WatchSource(@com.fasterxml.jackson.annotation.JsonIgnore UUID workId, UUID id, String application,String label,boolean observeAll, UUID threadId, String title, String kind, String replyScope,
                       boolean available) {}
    record WatchEvent(@com.fasterxml.jackson.annotation.JsonIgnore UUID workId, UUID id, UUID threadId, String threadTitle) {}
}
