package com.linkmind.channel;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
public interface WechatMapper {
    String INBOUND = """
            SELECT id, owner_id, thread_id, message_id, sender_id, turn_id, grant_version, text, decision,
                   decision_text, decision_at, send_state, send_id, server_id, checked_at, owner_turn, work_id, watch_id
            FROM wechat_inbox
            """;

    @Select("SELECT * FROM wechat_connection WHERE owner_id=#{owner}")
    Optional<Connection> connection(String owner);

    @Select("SELECT * FROM wechat_connection WHERE owner_id=#{owner} FOR UPDATE")
    Optional<Connection> lockConnection(String owner);

    @Insert("""
            INSERT INTO wechat_connection(owner_id, account_id, own_username, enabled, version, cursor, provider, model)
            VALUES (#{ownerId}, #{accountId}, #{ownUsername}, false, 1, 0, '', '')
            ON CONFLICT DO NOTHING
            """)
    void bindDirectory(Connection connection);

    @Insert("""
            INSERT INTO wechat_connection (owner_id, account_id, own_username, enabled, version, cursor, provider, model)
            VALUES (#{ownerId}, #{accountId}, #{ownUsername}, true, 1, #{cursor}, #{provider}, #{model})
            ON CONFLICT (owner_id) DO UPDATE
              SET enabled=true, version=wechat_connection.version+1, cursor=excluded.cursor,
                  provider=excluded.provider, model=excluded.model
            WHERE NOT wechat_connection.enabled AND wechat_connection.account_id=excluded.account_id
              AND wechat_connection.own_username=excluded.own_username
            """)
    void enable(Connection connection);

    @Update("UPDATE wechat_connection SET enabled=false, version=version+1 WHERE owner_id=#{owner} AND enabled")
    void disable(String owner);

    @Update("""
            UPDATE wechat_connection SET cursor=#{cursor} WHERE owner_id=#{owner}
              AND version=#{version} AND enabled AND cursor < #{cursor}
            """)
    void advance(@Param("owner") String owner, @Param("version") long version, @Param("cursor") long cursor);

    @Select("SELECT * FROM wechat_thread WHERE owner_id=#{owner} AND thread_id=#{thread}")
    Optional<Thread> thread(@Param("owner") String owner, @Param("thread") String thread);

    @Select("SELECT * FROM wechat_thread WHERE owner_id=#{owner} AND conversation_id=#{id}")
    Optional<Thread> ownedThread(@Param("owner") String owner, @Param("id") UUID id);

    @Select("SELECT * FROM wechat_thread WHERE owner_id=#{owner} AND available ORDER BY kind, title, conversation_id")
    List<Thread> threads(String owner);

    @Select("""
            SELECT id, work_id, conversation_id, account_id, reply_scope
            FROM delegated_work_wechat_source WHERE conversation_id=#{conversation}
            """)
    Optional<Watch> watch(UUID conversation);

    @Select("""
            SELECT s.id, 'wechat' AS application, s.conversation_id AS thread_id, h.title, h.kind, s.reply_scope,
                   h.available AND c.enabled AND c.account_id=s.account_id
                       AND h.thread_id IS DISTINCT FROM linked.thread_id AS available
            FROM delegated_work_wechat_source s JOIN wechat_thread h ON h.conversation_id=s.conversation_id
            JOIN wechat_connection c ON c.owner_id=h.owner_id
            LEFT JOIN wechat_owner_link linked ON linked.owner_id=h.owner_id
            WHERE s.work_id=#{work} ORDER BY h.kind, h.title, s.conversation_id
            """)
    List<WatchSource> watchSources(UUID work);

    @Insert("""
            INSERT INTO delegated_work_wechat_source (id, work_id, conversation_id, account_id, reply_scope)
            VALUES (#{id}, #{workId}, #{conversationId}, #{accountId}, #{replyScope})
            ON CONFLICT (conversation_id) DO UPDATE SET id=excluded.id, reply_scope=excluded.reply_scope
            WHERE delegated_work_wechat_source.work_id=excluded.work_id
              AND delegated_work_wechat_source.account_id=excluded.account_id
            """)
    int saveWatch(Watch watch);

    @Delete("DELETE FROM delegated_work_wechat_source WHERE work_id=#{work} AND conversation_id=#{thread}")
    void removeWatch(UUID work, UUID thread);

    @Update("UPDATE delegated_work_wechat_source SET id=gen_random_uuid() WHERE work_id=#{work}")
    void invalidateWatchedReplies(UUID work);

    @Insert("""
            INSERT INTO conversation(id, owner_id, entry, title, fixture_tools_allowed)
            VALUES (#{conversationId}, #{ownerId}, 'WECHAT', #{title}, false)
            """)
    void createConversation(Thread thread);

    @Insert("""
            INSERT INTO wechat_thread(owner_id, thread_id, conversation_id, title, kind)
            VALUES (#{ownerId}, #{threadId}, #{conversationId}, #{title}, #{kind})
            """)
    void createThread(Thread thread);

    @Update("""
            UPDATE wechat_thread SET title=#{title}, available=true
            WHERE owner_id=#{owner} AND thread_id=#{thread} AND kind=#{kind}
              AND (title IS DISTINCT FROM #{title} OR NOT available)
            """)
    void present(String owner, String thread, String kind, String title);

    @Update("""
            UPDATE wechat_thread SET available=true, last_observed_at=now()
            WHERE owner_id=#{owner} AND thread_id=#{thread}
            """)
    void observeThread(String owner, String thread);

    @Update("""
            <script>
            UPDATE wechat_thread SET available=false
            WHERE owner_id=#{owner} AND kind=#{kind} AND available
              AND (last_observed_at IS NULL OR last_observed_at &lt; #{started})
            <if test="!visible.isEmpty()">
              AND thread_id NOT IN
              <foreach collection="visible" item="thread" open="(" separator="," close=")">#{thread}</foreach>
            </if>
            </script>
            """)
    void hideMissing(String owner, String kind, List<String> visible, OffsetDateTime started);

    @Update("""
            UPDATE wechat_thread SET available=false
            WHERE owner_id=#{owner} AND thread_id=#{thread} AND kind='group'
              AND (last_observed_at IS NULL OR last_observed_at < #{started})
            """)
    void hideDepartedGroup(String owner, String thread, OffsetDateTime started);

    @Update("UPDATE wechat_thread SET guidance=#{text} WHERE owner_id=#{owner} AND conversation_id=#{id}")
    int guidance(@Param("owner") String owner, @Param("id") UUID id, @Param("text") String text);

    @Update("""
            UPDATE wechat_inbox
            SET decision=CASE WHEN decision IS NULL THEN 'IGNORE' ELSE decision END, send_state='CANCELLED'
            WHERE owner_id=#{owner} AND (#{thread,jdbcType=VARCHAR} IS NULL OR thread_id=#{thread})
              AND (decision IS NULL OR send_state='QUEUED' OR (decision='ASK' AND send_state IS NULL))
            """)
    void cancelPending(@Param("owner") String owner, @Param("thread") String thread);

    @Select("SELECT thread_id, challenge_thread_id, challenge, expires_at FROM wechat_owner_link WHERE owner_id=#{owner}")
    Optional<OwnerLink> ownerLink(String owner);

    @Insert("""
            INSERT INTO wechat_owner_link(owner_id, challenge_thread_id, challenge, expires_at)
            VALUES (#{owner}, #{thread}, #{challenge}, #{expires})
            ON CONFLICT (owner_id) DO UPDATE
            SET challenge_thread_id=excluded.challenge_thread_id, challenge=excluded.challenge, expires_at=excluded.expires_at
            """)
    void challenge(String owner, String thread, String challenge, OffsetDateTime expires);

    @Update("""
            UPDATE wechat_owner_link SET thread_id=#{thread}, challenge_thread_id=NULL, challenge=NULL, expires_at=NULL
            WHERE owner_id=#{owner}
            """)
    void link(String owner, String thread);

    @Update("UPDATE wechat_connection SET version=version+1 WHERE owner_id=#{owner}")
    void changeAccess(String owner);

    @Select("""
            SELECT c.id FROM conversation c WHERE c.owner_id=#{owner} AND (
                c.entry='MAIN' OR EXISTS (SELECT 1 FROM wechat_thread w WHERE w.owner_conversation_id=c.id)
            ) ORDER BY c.id FOR UPDATE OF c
            """)
    List<UUID> lockOwnerConversations(String owner);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM wechat_inbox w JOIN wechat_thread h USING (owner_id, thread_id)
                JOIN conversation_turn t ON t.id=w.turn_id
                WHERE w.turn_id=#{turn} AND (w.owner_turn OR h.owner_conversation_id=t.conversation_id)
            )
            """)
    boolean ownerIngress(UUID turn);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM wechat_inbox w
                JOIN wechat_thread h USING (owner_id, thread_id)
                JOIN wechat_connection c USING (owner_id)
                JOIN wechat_owner_link l USING (owner_id)
                JOIN conversation_turn t ON t.id=w.turn_id
                WHERE w.turn_id=#{turn} AND h.kind='direct' AND l.thread_id=w.thread_id
                  AND w.sender_id=h.thread_id
                  AND ((w.owner_turn AND t.entry='MAIN') OR h.owner_conversation_id=t.conversation_id)
                  AND c.enabled AND w.grant_version=c.version
            )
            """)
    boolean ownerTurnAllowed(UUID turn);

    @Select("SELECT wechat_group_memory_feed(#{turn})")
    Optional<UUID> groupMemoryFeed(UUID turn);

    @Insert("""
            INSERT INTO memory_social_feed(id, owner_id, application, account_key, channel_key, matter_id, matter_label, model_turn)
            SELECT #{feed}, w.owner_id, 'agent-wechat', c.account_id, w.thread_id, h.conversation_id, #{label}, w.turn_id
            FROM wechat_inbox w JOIN wechat_connection c USING (owner_id)
            JOIN wechat_thread h USING (owner_id, thread_id)
            WHERE w.turn_id=#{turn} AND h.kind='group' AND c.enabled AND w.grant_version=c.version
            ON CONFLICT(owner_id, application, account_key, channel_key) DO NOTHING
            """)
    void registerGroupMemory(UUID turn, UUID feed, String label);

    @Select("SELECT wechat_reply_memory_current(#{turn})")
    boolean replyMemoryCurrent(UUID turn);

    @Select(INBOUND + " WHERE turn_id=#{turn}")
    Optional<Inbound> turn(UUID turn);

    @Select(INBOUND + " WHERE owner_id=#{owner} AND message_id=#{message}")
    Optional<Inbound> message(@Param("owner") String owner, @Param("message") String message);

    @Select(INBOUND + " WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
    Optional<Inbound> lockInbound(@Param("owner") String owner, @Param("id") UUID id);

    @Select("""
            SELECT log.id, log.thread_id, log.thread_title FROM delegated_work_input input
            JOIN wechat_work_activity log ON log.id=CASE WHEN input.source='wechat' THEN input.source_id::uuid END
            WHERE input.source='wechat' AND input.work_id=#{work} AND input.turn_id=#{turn}
            ORDER BY log.received_at DESC, log.id DESC
            """)
    List<WatchEvent> watchEvents(UUID work, UUID turn);

    @Select("SELECT count(*) FROM wechat_work_activity WHERE owner_id=#{owner} AND decision='ASK' AND reply_allowed")
    long actionableQuestions(String owner);

    @Select("SELECT reply_allowed FROM wechat_work_activity WHERE id=#{id}")
    boolean replyAllowed(UUID id);

    @Insert("""
            INSERT INTO wechat_inbox(id, owner_id, thread_id, message_id, sender_id, turn_id, grant_version, text,
                owner_turn, work_id, watch_id)
            VALUES (#{id}, #{ownerId}, #{threadId}, #{messageId}, #{senderId}, #{turnId}, #{grantVersion}, #{text},
                #{ownerTurn}, #{workId}, #{watchId})
            """)
    void admit(Inbound inbound);

    @Update("""
            UPDATE wechat_inbox SET decision=#{decision}, decision_text=#{text}, decision_at=now(),
                send_state=CASE WHEN #{decision}='REPLY' THEN 'QUEUED' ELSE NULL END
            WHERE id=#{id} AND decision IS NULL
            """)
    int decide(@Param("id") UUID id, @Param("decision") String decision, @Param("text") String text);

    @Update("""
            UPDATE wechat_inbox SET turn_id=#{turn}, decision=NULL, decision_text=NULL
            WHERE id=#{id} AND decision='ASK'
            """)
    void continueQuestion(@Param("id") UUID id, @Param("turn") UUID turn);

    @Select(INBOUND + """
            WHERE owner_id=#{owner} AND send_state='QUEUED'
            ORDER BY decision_at, id LIMIT 10
            """)
    List<Inbound> queued(String owner);

    @Select(INBOUND + """
            WHERE owner_id=#{owner} AND send_state IN ('DISPATCHED','UNKNOWN')
              AND (send_state='DISPATCHED' OR send_id IS NOT NULL OR decision_at > now()-interval '1 hour')
              AND (checked_at IS NULL OR checked_at < now()-interval '10 seconds')
            ORDER BY checked_at NULLS FIRST, decision_at LIMIT 10
            """)
    List<Inbound> unsettled(String owner);

    @Update("""
            UPDATE wechat_inbox SET send_state=#{state}, send_id=coalesce(#{sendId},send_id), server_id=#{serverId}, checked_at=now()
            WHERE id=#{id} AND send_state IN ('QUEUED','DISPATCHED','UNKNOWN')
            """)
    void sendState(@Param("id") UUID id, @Param("state") String state,
                   @Param("sendId") String sendId, @Param("serverId") String serverId);

    @Insert("""
            INSERT INTO wechat_work_notice(id, owner_id, thread_id, grant_version, source_turn_id)
            SELECT d.id, c.owner_id, l.thread_id, c.version, #{turn}
            FROM delegated_work_message d JOIN delegated_work w ON w.id=d.work_id
            JOIN conversation main ON main.id=w.main_id
            JOIN wechat_connection c ON c.owner_id=main.owner_id AND c.enabled
            JOIN wechat_owner_link l ON l.owner_id=c.owner_id AND l.thread_id IS NOT NULL
            WHERE d.id=#{id} AND main.entry='MAIN' AND w.grant_version=main.fixture_tools_version
            ON CONFLICT (id) DO NOTHING
            """)
    void queueWorkNotice(UUID id, UUID turn);

    @Select("""
            SELECT n.id, n.thread_id, w.title || E'\\n' || d.text AS text, n.state
            FROM wechat_work_notice n JOIN delegated_work_message d ON d.id=n.id
            JOIN delegated_work w ON w.id=d.work_id
            WHERE n.owner_id=#{owner} AND (n.state='QUEUED'
              OR (n.state IN ('DISPATCHED','UNKNOWN') AND (n.checked_at IS NULL OR n.checked_at < now()-interval '10 seconds')
                  AND (n.send_id IS NOT NULL OR n.created_at > now()-interval '1 hour')))
            ORDER BY n.checked_at NULLS FIRST, n.created_at, n.id LIMIT 10
            """)
    List<WorkNotice> workNotices(String owner);

    @Update("""
            UPDATE wechat_work_notice n SET state='DISPATCHED', checked_at=now()
            FROM wechat_connection c, wechat_owner_link l, delegated_work_message d, delegated_work w, conversation main
            WHERE n.id=#{id} AND n.state='QUEUED' AND c.owner_id=n.owner_id AND c.enabled AND c.version=n.grant_version
              AND l.owner_id=c.owner_id AND l.thread_id=n.thread_id AND d.id=n.id AND w.id=d.work_id
              AND main.id=w.main_id AND main.owner_id=n.owner_id AND w.grant_version=main.fixture_tools_version
              AND w.state<>'WITHDRAWN' AND (d.kind<>'QUESTION' OR (w.state='WAITING' AND w.version=d.version))
              AND wechat_reply_memory_current(n.source_turn_id)
            """)
    int claimWorkNotice(UUID id);

    @Update("""
            UPDATE wechat_work_notice SET state=#{state}, send_id=coalesce(#{sendId},send_id),
                server_id=#{serverId}, checked_at=now()
            WHERE id=#{id} AND state IN ('QUEUED','DISPATCHED','UNKNOWN')
            """)
    void workNoticeState(UUID id, String state, String sendId, String serverId);

    @Update("UPDATE wechat_work_notice SET state='CANCELLED' WHERE owner_id=#{owner} AND state='QUEUED'")
    void cancelWorkNotices(String owner);

    @Update("UPDATE wechat_work_notice SET state='CANCELLED' WHERE id=#{id} AND state='QUEUED'")
    void cancelQueuedWorkNotice(UUID id);

    record WorkNotice(UUID id, String threadId, String text, String state) {}

    record Connection(String ownerId, String accountId, String ownUsername, boolean enabled, long version,
                      long cursor, String provider, String model) {}
    record Thread(String ownerId, String threadId, UUID conversationId, String title, String kind,
                  String guidance, UUID ownerConversationId, boolean available, OffsetDateTime lastObservedAt) {}
    record OwnerLink(String threadId, String challengeThreadId, String challenge, OffsetDateTime expiresAt) {}
    record Inbound(UUID id, String ownerId, String threadId, String messageId, String senderId, UUID turnId,
                   long grantVersion, String text, String decision, String decisionText, OffsetDateTime decisionAt,
                   String sendState, String sendId, String serverId, OffsetDateTime checkedAt, boolean ownerTurn,
                   UUID workId, UUID watchId) {}
    record Watch(UUID id, UUID workId, UUID conversationId, String accountId, String replyScope) {}
    record WatchSource(UUID id, String application, UUID threadId, String title, String kind, String replyScope,
                       boolean available) {}
    record WatchEvent(UUID id, UUID threadId, String threadTitle) {}
}
