package com.linkmind.account;

import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Mapper
interface AdminSetupMapper {
    @Insert("INSERT INTO user_account(id,username,role,password_hash) VALUES(#{id},'admin','ADMIN',#{hash}) ON CONFLICT DO NOTHING")
    int create(UUID id, String hash);

    @UpdateProvider(type = Migration.class, method = "lock")
    void lockWorkspace();

    @Select("""
            SELECT EXISTS(SELECT FROM conversation_turn t JOIN conversation c ON c.id=t.conversation_id
                          WHERE c.owner_id='local' AND (t.state IN ('RUNNING','QUEUED') OR t.worker_until>now()))
            """)
    boolean hasUnfinishedTurns();

    record Token(UUID id, String secret) {}
    record Authorization(String reference, long version, String sealed) {}
    record Form(UUID id, UUID connection, long revision, String payload, String result) {}

    @Select("SELECT id,secret FROM app_connection WHERE owner_id='local' AND auth='TOKEN' AND secret IS NOT NULL")
    List<Token> tokens();

    @Update("UPDATE app_connection SET secret=#{secret} WHERE owner_id='local' AND id=#{id}")
    void saveToken(UUID id, String secret);

    @Select("SELECT reference,version,sealed FROM connector_oauth WHERE owner_id='local'")
    List<Authorization> authorizations();

    @Update("UPDATE connector_oauth SET sealed=#{sealed} WHERE owner_id='local' AND reference=#{reference}")
    void saveAuthorization(String reference, String sealed);

    @Select("""
            SELECT id,connection_id,revision,payload,result FROM connector_operation
            WHERE owner_id='local' AND state='PENDING' AND kind='CALL' AND result IS NOT NULL
            """)
    List<Form> forms();

    @Update("UPDATE connector_operation SET result=#{result} WHERE owner_id='local' AND id=#{id}")
    void saveForm(UUID id, String result);

    @UpdateProvider(type = Migration.class, method = "transfer")
    void transfer(@Param("owner") String owner);

    final class Migration {
        private static final List<String> TABLES = List.of(
                "conversation_runtime_settings", "conversation_notice", "assistant_preferences",
                "delivery_preference", "release_reading", "app_connection", "connector_oauth", "connector_operation",
                "channel_connection", "channel_event", "channel_owner_link", "channel_resource", "channel_work_notice",
                "memory_audience", "memory_citation_range", "memory_embedding", "memory_grant", "memory_item",
                "memory_job", "memory_operation", "memory_owner", "memory_social_actor", "memory_social_feed",
                "memory_source_exclusion", "memory_topic_member", "memory_topic_move", "memory_topic_review",
                "voice_clip", "voice_preference", "voice_profile");

        public static String lock() {
            return "SET LOCAL lock_timeout='5s'; LOCK TABLE " + String.join(", ", TABLES)
                    + ", conversation, conversation_turn IN SHARE ROW EXCLUSIVE MODE";
        }

        // One PostgreSQL statement updates both sides of composite foreign keys without disabling any checks.
        public static String transfer() {
            return TABLES.stream().map(table -> "move_" + table + " AS (UPDATE " + table
                    + " SET owner_id=#{owner} WHERE owner_id='local')")
                    .collect(Collectors.joining(", ", "WITH ", " UPDATE conversation SET owner_id=#{owner} WHERE owner_id='local'"));
        }
    }
}
