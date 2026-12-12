package com.linkmind.channel;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface ChannelMapper {
    String INBOUND = """
            SELECT id, owner_id, thread_id, message_id, sender_id, turn_id, grant_version, text, decision,
                   decision_text, decision_at, send_state, send_id, server_id, checked_at, owner_turn, reply_work_id, reply_subscription_id
            FROM channel_event WHERE connection_id IN (SELECT id FROM channel_route)
            """;

    @Select("SELECT owner_id,account_id,own_username,enabled,version,cursor,provider,model,application,label FROM channel_route WHERE owner_id=#{owner}")
    Optional<Connection> connection(String owner);

    @Select("SELECT owner_id,account_id,own_username,enabled,version,cursor,provider,model,application,label FROM channel_route WHERE owner_id=#{owner} FOR UPDATE")
    Optional<Connection> lockConnection(String owner);

    @Insert("""
            INSERT INTO channel_connection(owner_id, account_id, own_username, enabled, version, cursor, provider, model, application,label,selected,can_initiate,receive_replies,record_memory)
            VALUES (#{ownerId}, #{accountId}, #{ownUsername}, false, 1, 0, '', '', #{application},#{label},true,true,true,true)
            ON CONFLICT DO NOTHING
            """)
    void bindDirectory(Connection connection);

    @Insert("""
            INSERT INTO channel_connection (owner_id, account_id, own_username, enabled, version, cursor, provider, model, application,label,selected,can_initiate,receive_replies,record_memory)
            VALUES (#{ownerId}, #{accountId}, #{ownUsername}, true, 1, #{cursor}, #{provider}, #{model},#{application},#{label},true,true,true,true)
            ON CONFLICT (owner_id) WHERE selected DO UPDATE
              SET enabled=true, version=channel_connection.version+1, cursor=excluded.cursor,
                  provider=excluded.provider, model=excluded.model
            WHERE NOT channel_connection.enabled AND channel_connection.application=excluded.application AND channel_connection.account_id=excluded.account_id
              AND channel_connection.own_username=excluded.own_username
            """)
    void enable(Connection connection);

    @Update("UPDATE channel_route SET enabled=false, version=version+1 WHERE owner_id=#{owner} AND enabled")
    void disable(String owner);

    @Update("""
            UPDATE channel_route SET cursor=#{cursor} WHERE owner_id=#{owner}
              AND version=#{version} AND enabled AND cursor < #{cursor}
            """)
    void advance(@Param("owner") String owner, @Param("version") long version, @Param("cursor") long cursor);

    @Select("SELECT owner_id,thread_id,conversation_id,title,kind,guidance,owner_conversation_id,available,last_observed_at FROM channel_thread WHERE owner_id=#{owner} AND thread_id=#{thread}")
    Optional<Thread> thread(@Param("owner") String owner, @Param("thread") String thread);

    @Select("SELECT owner_id,thread_id,conversation_id,title,kind,guidance,owner_conversation_id,available,last_observed_at FROM channel_thread WHERE owner_id=#{owner} AND conversation_id=#{id}")
    Optional<Thread> ownedThread(@Param("owner") String owner, @Param("id") UUID id);

    @Select("SELECT owner_id,thread_id,conversation_id,title,kind,guidance,owner_conversation_id,available,last_observed_at FROM channel_thread WHERE owner_id=#{owner} AND available ORDER BY kind, title, conversation_id")
    List<Thread> threads(String owner);

    @Select("""
            SELECT id, work_id, conversation_id, account_id, reply_scope
            FROM channel_subscription WHERE conversation_id=#{conversation} ORDER BY work_id
            """)
    List<Watch> watches(UUID conversation);

    default Optional<Watch> watch(UUID conversation, UUID work) {
        return watches(conversation).stream().filter(w -> w.workId().equals(work)).findFirst();
    }

    @Insert("INSERT INTO channel_delivery(event_id,work_id,subscription_id) VALUES(#{event},#{work},#{watch})")
    void deliver(UUID event, UUID work, UUID watch);

    @Select("""
            SELECT s.id, c.application,c.label,h.observe_all,s.conversation_id AS thread_id, h.title, h.kind, s.reply_scope,
                   h.available AND c.enabled AND c.account_id=s.account_id
                       AND h.thread_id IS DISTINCT FROM linked.thread_id AS available
            FROM channel_subscription s JOIN channel_thread h ON h.conversation_id=s.conversation_id
            JOIN channel_route c ON c.owner_id=h.owner_id
            LEFT JOIN channel_owner_link linked ON linked.connection_id=h.connection_id
            WHERE s.work_id=#{work} ORDER BY h.kind, h.title, s.conversation_id
            """)
    List<WatchSource> watchSources(UUID work);

    @Insert("""
            INSERT INTO channel_subscription (id, work_id, conversation_id, account_id, reply_scope)
            VALUES (#{id}, #{workId}, #{conversationId}, #{accountId}, #{replyScope})
            ON CONFLICT (work_id,conversation_id) DO UPDATE SET id=excluded.id, reply_scope=excluded.reply_scope
            WHERE channel_subscription.work_id=excluded.work_id
              AND channel_subscription.account_id=excluded.account_id
            """)
    int saveWatch(Watch watch);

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
            VALUES (#{ownerId}, #{threadId}, #{conversationId}, #{title}, #{kind}, (SELECT id FROM channel_route WHERE owner_id=#{ownerId}))
            """)
    void createThread(Thread thread);

    @Update("""
            UPDATE channel_resource SET title=#{title}, available=true
            WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route) AND thread_id=#{thread} AND kind=#{kind}
              AND (title IS DISTINCT FROM #{title} OR NOT available)
            """)
    void present(String owner, String thread, String kind, String title);

    @Update("""
            UPDATE channel_resource SET available=true, last_observed_at=now()
            WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route) AND thread_id=#{thread}
            """)
    void observeThread(String owner, String thread);

    @Update("""
            <script>
            UPDATE channel_resource SET available=false
            WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route) AND kind=#{kind} AND available
              AND (last_observed_at IS NULL OR last_observed_at &lt; #{started})
            <if test="!visible.isEmpty()">
              AND thread_id NOT IN
              <foreach collection="visible" item="thread" open="(" separator="," close=")">#{thread}</foreach>
            </if>
            </script>
            """)
    void hideMissing(String owner, String kind, List<String> visible, OffsetDateTime started);

    @Update("""
            UPDATE channel_resource SET available=false
            WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route) AND thread_id=#{thread} AND kind='group'
              AND (last_observed_at IS NULL OR last_observed_at < #{started})
            """)
    void hideDepartedGroup(String owner, String thread, OffsetDateTime started);

    @Update("UPDATE channel_resource SET guidance=#{text} WHERE owner_id=#{owner} AND conversation_id=#{id}")
    int guidance(@Param("owner") String owner, @Param("id") UUID id, @Param("text") String text);

    @Update("""
            UPDATE channel_event
            SET decision=CASE WHEN decision IS NULL THEN 'IGNORE' ELSE decision END, send_state='CANCELLED'
            WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route) AND (#{thread,jdbcType=VARCHAR} IS NULL OR thread_id=#{thread})
              AND (decision IS NULL OR send_state='QUEUED' OR (decision='ASK' AND send_state IS NULL))
            """)
    void cancelPending(@Param("owner") String owner, @Param("thread") String thread);

    @Update("""
            UPDATE channel_event i SET decision=coalesce(i.decision,'IGNORE'),send_state='CANCELLED'
            FROM channel_thread h WHERE h.owner_id=#{owner} AND i.connection_id=h.connection_id
                AND i.thread_id=h.thread_id AND NOT h.available
                AND (i.decision IS NULL OR i.send_state='QUEUED' OR (i.decision='ASK' AND i.send_state IS NULL))
            """)
    void cancelUnavailable(String owner);

    @Select("SELECT thread_id, challenge_thread_id, challenge, expires_at FROM channel_owner_link WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route)")
    Optional<OwnerLink> ownerLink(String owner);

    @Insert("""
            INSERT INTO channel_owner_link(owner_id, challenge_thread_id, challenge, expires_at,connection_id)
            VALUES (#{owner}, #{thread}, #{challenge}, #{expires},(SELECT id FROM channel_route WHERE owner_id=#{owner}))
            ON CONFLICT (connection_id) DO UPDATE
            SET challenge_thread_id=excluded.challenge_thread_id, challenge=excluded.challenge, expires_at=excluded.expires_at
            """)
    void challenge(String owner, String thread, String challenge, OffsetDateTime expires);

    @Update("""
            UPDATE channel_owner_link SET thread_id=#{thread}, challenge_thread_id=NULL, challenge=NULL, expires_at=NULL
            WHERE owner_id=#{owner} AND connection_id IN (SELECT id FROM channel_route)
            """)
    void link(String owner, String thread);

    @Update("UPDATE channel_route SET version=version+1 WHERE owner_id=#{owner}")
    void changeAccess(String owner);

    @Select("""
            SELECT c.id FROM conversation c WHERE c.owner_id=#{owner} AND (
                c.entry='MAIN' OR EXISTS (SELECT 1 FROM channel_thread w WHERE w.owner_conversation_id=c.id)
            ) ORDER BY c.id FOR UPDATE OF c
            """)
    List<UUID> lockOwnerConversations(String owner);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM channel_event w JOIN channel_thread h USING (owner_id, connection_id, thread_id)
                JOIN conversation_turn t ON t.id=w.turn_id
                WHERE w.turn_id=#{turn} AND (w.owner_turn OR h.owner_conversation_id=t.conversation_id)
            )
            """)
    boolean ownerIngress(UUID turn);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM channel_event w
                JOIN channel_thread h USING (owner_id, connection_id, thread_id)
                JOIN channel_route c ON c.id=w.connection_id
                JOIN channel_owner_link l ON l.connection_id=w.connection_id
                JOIN conversation_turn t ON t.id=w.turn_id
                WHERE w.turn_id=#{turn} AND h.kind='direct' AND l.thread_id=w.thread_id
                  AND w.sender_id=h.thread_id
                  AND ((w.owner_turn AND t.entry='MAIN') OR h.owner_conversation_id=t.conversation_id)
                  AND c.enabled AND w.grant_version=c.version
            )
            """)
    boolean ownerTurnAllowed(UUID turn);

    @Select("SELECT channel_group_memory_feed(#{turn})")
    Optional<UUID> groupMemoryFeed(UUID turn);

    @Insert("""
            INSERT INTO memory_social_feed(id, owner_id, application, account_key, channel_key, matter_id, matter_label, model_turn)
            SELECT #{feed}, w.owner_id, c.application, c.account_id, w.thread_id, h.conversation_id, #{label}, w.turn_id
            FROM channel_event w JOIN channel_thread h USING (owner_id, connection_id, thread_id)
            JOIN channel_route c ON c.id=w.connection_id
            WHERE w.turn_id=#{turn} AND h.kind='group' AND c.enabled AND w.grant_version=c.version
            ON CONFLICT(owner_id, application, account_key, channel_key) DO NOTHING
            """)
    void registerGroupMemory(UUID turn, UUID feed, String label);

    @Select("SELECT channel_reply_memory_current(#{turn})")
    boolean replyMemoryCurrent(UUID turn);

    @Select(INBOUND + " AND turn_id=#{turn}")
    Optional<Inbound> turn(UUID turn);

    @Select(INBOUND + " AND owner_id=#{owner} AND thread_id=#{thread} AND message_id=#{message}")
    Optional<Inbound> message(String owner, String thread, String message);

    @Select(INBOUND + " AND owner_id=#{owner} AND id=#{id} FOR UPDATE")
    Optional<Inbound> lockInbound(@Param("owner") String owner, @Param("id") UUID id);

    @Select("""
            SELECT log.id, log.thread_id, log.thread_title FROM delegated_work_input input
            JOIN channel_activity log ON log.id=CASE WHEN input.source='channel' THEN input.source_id::uuid END
            JOIN channel_delivery d ON d.event_id=log.id AND d.work_id=input.work_id
            WHERE input.source='channel' AND input.work_id=#{work} AND input.turn_id=#{turn}
            ORDER BY log.received_at DESC, log.id DESC
            """)
    List<WatchEvent> watchEvents(UUID work, UUID turn);

    @Select("SELECT count(*) FROM channel_activity WHERE owner_id=#{owner} AND decision='ASK' AND reply_allowed")
    long actionableQuestions(String owner);

    @Select("SELECT reply_allowed FROM channel_activity WHERE id=#{id}")
    boolean replyAllowed(UUID id);

    @Insert("""
            INSERT INTO channel_event(id, owner_id, thread_id, message_id, sender_id, turn_id, grant_version, text,
                owner_turn, reply_work_id, reply_subscription_id, connection_id)
            VALUES (#{id}, #{ownerId}, #{threadId}, #{messageId}, #{senderId}, #{turnId}, #{grantVersion}, #{text},
                #{ownerTurn}, #{workId}, #{watchId}, (SELECT id FROM channel_route WHERE owner_id=#{ownerId}))
            """)
    void admit(Inbound inbound);

    @Update("""
            UPDATE channel_event SET decision=#{decision}, decision_text=#{text}, decision_at=now(),
                send_state=CASE WHEN #{decision}='REPLY' THEN 'QUEUED' ELSE NULL END
            WHERE id=#{id} AND decision IS NULL
            """)
    int decide(@Param("id") UUID id, @Param("decision") String decision, @Param("text") String text);

    @Update("""
            UPDATE channel_event SET turn_id=#{turn}, decision=NULL, decision_text=NULL
            WHERE id=#{id} AND decision='ASK'
            """)
    void continueQuestion(@Param("id") UUID id, @Param("turn") UUID turn);

    @Select(INBOUND + """
            AND owner_id=#{owner} AND send_state='QUEUED'
            ORDER BY decision_at, id LIMIT 10
            """)
    List<Inbound> queued(String owner);

    @Select(INBOUND + """
            AND owner_id=#{owner} AND send_state IN ('DISPATCHED','UNKNOWN')
              AND (send_state='DISPATCHED' OR send_id IS NOT NULL OR decision_at > now()-interval '1 hour')
              AND (checked_at IS NULL OR checked_at < now()-interval '10 seconds')
            ORDER BY checked_at NULLS FIRST, decision_at LIMIT 10
            """)
    List<Inbound> unsettled(String owner);

    @Update("""
            UPDATE channel_event SET send_state=#{state}, send_id=coalesce(#{sendId},send_id), server_id=#{serverId}, checked_at=now()
            WHERE id=#{id} AND send_state IN ('QUEUED','DISPATCHED','UNKNOWN')
            """)
    void sendState(@Param("id") UUID id, @Param("state") String state,
                   @Param("sendId") String sendId, @Param("serverId") String serverId);

    @Insert("""
            INSERT INTO channel_work_notice(id, owner_id, thread_id, grant_version, source_turn_id, connection_id)
            SELECT d.id, c.owner_id, l.thread_id, c.version, #{turn},c.id
            FROM delegated_work_message d JOIN delegated_work w ON w.id=d.work_id
            JOIN conversation main ON main.id=w.main_id
            JOIN channel_route c ON c.owner_id=main.owner_id AND c.enabled
            JOIN channel_owner_link l ON l.connection_id=c.id AND l.thread_id IS NOT NULL
            WHERE d.id=#{id} AND main.entry='MAIN' AND w.grant_version=main.fixture_tools_version
            ON CONFLICT (id) DO NOTHING
            """)
    void queueWorkNotice(UUID id, UUID turn);

    @Select("""
            SELECT n.id, n.thread_id, w.title || E'\\n' || d.text AS text, n.state
            FROM channel_work_notice n JOIN delegated_work_message d ON d.id=n.id
            JOIN delegated_work w ON w.id=d.work_id
            WHERE n.owner_id=#{owner} AND n.connection_id IN (SELECT id FROM channel_route) AND (n.state='QUEUED'
              OR (n.state IN ('DISPATCHED','UNKNOWN') AND (n.checked_at IS NULL OR n.checked_at < now()-interval '10 seconds')
                  AND (n.send_id IS NOT NULL OR n.created_at > now()-interval '1 hour')))
            ORDER BY n.checked_at NULLS FIRST, n.created_at, n.id LIMIT 10
            """)
    List<WorkNotice> workNotices(String owner);

    @Update("""
            UPDATE channel_work_notice n SET state='DISPATCHED', checked_at=now()
            FROM channel_route c, channel_owner_link l, delegated_work_message d, delegated_work w, conversation main
            WHERE n.id=#{id} AND n.state='QUEUED' AND c.id=n.connection_id AND c.enabled AND c.version=n.grant_version
              AND l.connection_id=c.id AND l.thread_id=n.thread_id AND d.id=n.id AND w.id=d.work_id
              AND main.id=w.main_id AND main.owner_id=n.owner_id AND w.grant_version=main.fixture_tools_version
              AND w.state<>'WITHDRAWN' AND (d.kind<>'QUESTION' OR (w.state='WAITING' AND w.version=d.version))
              AND channel_reply_memory_current(n.source_turn_id)
            """)
    int claimWorkNotice(UUID id);

    @Update("""
            UPDATE channel_work_notice SET state=#{state}, send_id=coalesce(#{sendId},send_id),
                server_id=#{serverId}, checked_at=now()
            WHERE id=#{id} AND state IN ('QUEUED','DISPATCHED','UNKNOWN')
            """)
    void workNoticeState(UUID id, String state, String sendId, String serverId);

    @Update("UPDATE channel_work_notice SET state='CANCELLED' WHERE owner_id=#{owner} AND state='QUEUED'")
    void cancelWorkNotices(String owner);

    @Update("UPDATE channel_work_notice SET state='CANCELLED' WHERE id=#{id} AND state='QUEUED'")
    void cancelQueuedWorkNotice(UUID id);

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
            """)
    Optional<Attachment> attachment(String owner, UUID id);

    record Permissions(UUID connection, long version, boolean archiveRead, boolean receiveReplies,
                       boolean directSend, boolean recordMemory, boolean canInitiate, boolean mediaRead) {}

    @Select("SELECT id,version,archive_read,receive_replies,direct_send,record_memory,can_initiate,media_read FROM channel_route WHERE owner_id=#{owner}")
    Optional<Permissions> permissions(String owner);

    @Update("""
            UPDATE channel_route SET archive_read=#{p.archiveRead},receive_replies=#{p.receiveReplies},
                media_read=#{p.mediaRead},can_initiate=#{p.canInitiate},direct_send=#{p.directSend} AND #{p.canInitiate},record_memory=#{p.recordMemory},version=version+1
            WHERE owner_id=#{owner} AND id=#{p.connection} AND version=#{p.version}
            """)
    int permissionsChange(String owner, Permissions p);

    record Access(UUID id, boolean history, boolean observeAll) {}

    @Select("SELECT conversation_id,history_allowed,observe_all FROM channel_thread WHERE owner_id=#{owner} AND conversation_id=#{id}")
    Optional<Access> access(String owner, UUID id);

    @Update("UPDATE channel_resource SET history_allowed=#{history},observe_all=#{observe} WHERE conversation_id=#{id} AND owner_id=#{owner}")
    int accessChange(String owner, UUID id, boolean history, boolean observe);

    @Select("SELECT conversation_id,history_allowed,observe_all FROM channel_thread WHERE owner_id=#{owner} AND (history_allowed OR observe_all)")
    List<Access> overrides(String owner);

    @Select("SELECT EXISTS(SELECT FROM channel_thread r JOIN channel_subscription s USING(conversation_id) WHERE r.owner_id=#{owner} AND r.thread_id=#{thread} AND r.observe_all)")
    boolean observing(String owner,String thread);

    record WorkNotice(UUID id, String threadId, String text, String state) {}

    record Connection(String ownerId, String accountId, String ownUsername, boolean enabled, long version,
                      long cursor, String provider, String model, String application, String label) {}
    record Thread(String ownerId, String threadId, UUID conversationId, String title, String kind,
                  String guidance, UUID ownerConversationId, boolean available, OffsetDateTime lastObservedAt) {}
    record OwnerLink(String threadId, String challengeThreadId, String challenge, OffsetDateTime expiresAt) {}
    record Inbound(UUID id, String ownerId, String threadId, String messageId, String senderId, UUID turnId,
                   long grantVersion, String text, String decision, String decisionText, OffsetDateTime decisionAt,
                   String sendState, String sendId, String serverId, OffsetDateTime checkedAt, boolean ownerTurn,
                   UUID workId, UUID watchId) {}
    record Watch(UUID id, UUID workId, UUID conversationId, String accountId, String replyScope) {}
    record WatchSource(UUID id, String application,String label,boolean observeAll, UUID threadId, String title, String kind, String replyScope,
                       boolean available) {}
    record WatchEvent(UUID id, UUID threadId, String threadTitle) {}
}
