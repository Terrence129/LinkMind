package com.linkmind.connector;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
public interface ConnectorMapper {
    record Approval(@com.fasterxml.jackson.annotation.JsonRawValue String modes, UUID revision) {}

    @Select("SELECT modes::text AS modes,revision FROM connector_approval WHERE owner_id=#{owner}")
    Optional<Approval> approval(String owner);

    @Insert("""
            INSERT INTO connector_approval(owner_id,modes)
            VALUES(#{owner},jsonb_strip_nulls(jsonb_build_object(#{scope}::text,#{mode}::text)))
            ON CONFLICT(owner_id) DO UPDATE SET
                modes=jsonb_strip_nulls(connector_approval.modes || jsonb_build_object(#{scope}::text,#{mode}::text)),
                revision=excluded.revision
            WHERE connector_approval.revision=#{revision}
            """)
    int setApproval(String owner,String scope,String mode,UUID revision);

    record Preference(String email,UUID revision) {}

    @Select("SELECT email,revision FROM delivery_preference WHERE owner_id=#{owner}")
    Optional<Preference> preference(String owner);

    @Insert("""
            INSERT INTO delivery_preference(owner_id,email) VALUES(#{owner},#{email})
            ON CONFLICT(owner_id) DO UPDATE SET email=excluded.email, revision=excluded.revision
            WHERE delivery_preference.revision=#{revision}
            """)
    int savePreference(String owner,String email,UUID revision);

    record Account(UUID id, String owner, String name, String account, String endpoint, String auth, String secret,
                   String spec, String status, long version, String tools, String allowed, String automatic, String error, boolean initialDiscovery,UUID credentialId,String serviceId) {}
    record Operation(UUID id, String owner, UUID conversation, UUID turn, long cutoff, UUID connection,
                     Long revision, String kind, String payload, String state, String detail, String result,
                     boolean resume, OffsetDateTime created, String lastHash, long tick, boolean followPages,
                     OffsetDateTime checkedAt, OffsetDateTime gapStart, OffsetDateTime gapEnd, boolean gmailHistory, String gmailHistoryId) {}

    String ACCOUNTS = """
            SELECT id,owner_id,name,account,endpoint,auth,secret,spec,status,version,tools,allowed,automatic,error,initial_discovery,credential_id,service_id
            FROM app_connection WHERE owner_id=#{owner} AND status <> 'DISCONNECTED'
            """;
    String OPS = """
            SELECT id,owner_id,conversation_id,source_turn,cutoff,connection_id,revision,kind,payload,state,detail,result,
                   resume,created_at,last_hash,tick,follow_pages,checked_at,lower(last_gap),upper(last_gap),gmail_history,gmail_history_id
            FROM connector_operation o WHERE owner_id=#{owner}
            """;

    @Insert("""
            INSERT INTO app_connection(id,owner_id,name,account,endpoint,auth,secret,spec,status,initial_discovery,credential_id,service_id)
            VALUES(#{id},#{owner},#{name},#{account},#{endpoint},#{auth},#{secret},#{spec},'DRAFT',#{initialDiscovery},#{credentialId},#{serviceId})
            """)
    void create(Account row);

    @Insert("INSERT INTO connector_credential(owner_id,id,application,ciphertext) VALUES(#{owner},#{id},#{app},#{cipher})")
    void createKey(String owner,UUID id,String app,String cipher);

    @Select("SELECT ciphertext FROM connector_credential WHERE owner_id=#{owner} AND id=#{id} AND application=#{app}")
    Optional<String> keyCipher(String owner,UUID id,String app);

    @Select("SELECT application FROM connector_credential WHERE owner_id=#{owner} AND id=#{id} FOR UPDATE")
    Optional<String> lockKey(String owner,UUID id);

    @Select(ACCOUNTS+" AND credential_id=#{id} ORDER BY id FOR UPDATE")
    List<Account> siblings(String owner,UUID id);

    @Update("UPDATE connector_credential SET ciphertext=#{cipher} WHERE owner_id=#{owner} AND id=#{id}")
    int replaceKey(String owner,UUID id,String cipher);

    @Delete("""
            DELETE FROM connector_credential WHERE owner_id=#{owner} AND id=#{id}
              AND NOT EXISTS (SELECT 1 FROM app_connection WHERE owner_id=#{owner} AND credential_id=#{id})
            """)
    void deleteUnusedKey(String owner,UUID id);

    record Identity(UUID id,String name,String account) {}

    @Select("SELECT id,name,account FROM app_connection WHERE owner_id=#{owner} AND status<>'DISCONNECTED'")
    List<Identity> identities(String owner);

    @Select("SELECT id FROM app_connection WHERE owner_id=#{owner} AND status<>'DISCONNECTED' AND endpoint=#{url} AND spec IS NOT DISTINCT FROM #{spec}")
    List<UUID> compatible(String owner,String url,String spec);

    @Select("""
            SELECT o.id FROM connector_operation o JOIN conversation_message m
              ON m.conversation_id=o.conversation_id AND m.client_message_id=o.id AND o.receipt_turn=m.turn_id
              WHERE o.owner_id=#{owner} AND o.conversation_id=#{conversation}
            """)
    List<UUID> receipts(String owner,UUID conversation);

    record Selection(String id, boolean callable) {}

    // One row per local discovery. A page can contain IDs even if its first hit is ambiguous.
    @Select("""
            SELECT CASE WHEN tc.tool='connector_describe' THEN tc.receipt->>'id'
                        WHEN tc.receipt#>>'{tools,0,deferred}' IS NULL THEN tc.receipt#>>'{tools,0,id}' END AS id,
                   tc.tool='connector_describe' OR jsonb_path_exists(tc.receipt,'$.tools[*].id') AS callable
            FROM conversation_tool_call tc
            JOIN conversation_turn t ON t.id=tc.turn_id
            JOIN conversation c ON c.id=t.conversation_id
            WHERE tc.turn_id=#{turn} AND c.owner_id=#{owner} AND tc.access_version=c.fixture_tools_version
              AND tc.state='SUCCEEDED'
              AND ((tc.tool='connector_search' AND tc.receipt#>'{tools,0}' IS NOT NULL)
                OR (tc.tool='connector_describe' AND tc.receipt->>'id' IS NOT NULL))
            ORDER BY tc.step DESC, tc.batch_index LIMIT 40
            """)
    List<Selection> nominations(String owner,UUID turn);

    record Revision(UUID id,long version) {}
    @Select("""
            SELECT id,version FROM app_connection WHERE owner_id=#{owner} AND status<>'DISCONNECTED'
              AND (NOT #{onlyReady} OR status='READY') ORDER BY name,account,id
            """)
    List<Revision> revisions(String owner,boolean onlyReady);

    @Select("<script><![CDATA["+ACCOUNTS+"]]>" + """
            AND id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Account> accounts(String owner,List<UUID> ids);

    @Select(ACCOUNTS+" AND id=#{id}")
    Optional<Account> account(String owner,UUID id);

    @Select(ACCOUNTS+" AND id=#{id} FOR UPDATE")
    Optional<Account> lock(String owner,UUID id);

    @Update("""
            UPDATE app_connection SET version=version+1,status=#{status},tools=#{tools},allowed=#{allowed},
                credential_id=#{credentialId},initial_discovery=#{initialDiscovery},automatic=#{automatic},secret=#{secret},error=#{error},spec=CASE WHEN #{status}='DISCONNECTED' THEN NULL ELSE spec END
            WHERE owner_id=#{owner} AND id=#{id} AND version=#{version} AND status<>'DISCONNECTED'
            """)
    int change(Account next);

    @Update("""
            UPDATE connector_operation SET state=CASE WHEN state='PENDING' THEN 'EXPIRED' ELSE 'STOPPED' END,
                detail='连接或权限已变更',changed_at=now(),resume=false,result=NULL
            WHERE connection_id=#{id} AND state IN ('PENDING','ACTIVE','RETRYING')
            """)
    void retire(UUID id);

    @Update("""
            UPDATE connector_operation SET state=CASE WHEN state='PENDING' THEN 'EXPIRED' ELSE 'STOPPED' END,
                detail='事项指令或状态已变更',changed_at=now(),resume=false,result=NULL
            WHERE conversation_id=#{worker} AND state IN ('PENDING','ACTIVE','RETRYING')
            """)
    void stopForWork(UUID worker);

    // Acquire the insert's FK lock before the connection, matching dispatch order.
    // KEY SHARE is compatible with sibling proposals, including reads on other accounts.
    @Select("SELECT id FROM conversation WHERE owner_id=#{owner} AND id=#{conversation} FOR KEY SHARE")
    Optional<UUID> holdConversation(Operation row);

    @Insert("""
            INSERT INTO connector_operation(id,owner_id,conversation_id,source_turn,cutoff,connection_id,revision,kind,payload,state)
            VALUES(#{id},#{owner},#{conversation},#{turn},#{cutoff},#{connection},#{revision},#{kind},#{payload},#{state})
            """)
    void insert(Operation operation);

    @Update("""
            UPDATE connector_operation SET connection_id=#{connection},revision=#{version},result=#{result},
                state='RESUMED',detail='本人已选择连接，请重新查重和核验资源',resume=true,changed_at=now()
            WHERE id=#{id} AND state='PENDING'
            """)
    int bind(UUID id,UUID connection,long version,String result);

    @Select(OPS+" AND id=#{id}")
    Optional<Operation> operation(String owner, UUID id);

    // A completed read is never an invitation to replay the same lookup in another account.
    @Select("""
            SELECT DISTINCT a.account FROM connector_current_operation o
            JOIN app_connection a ON a.id=o.connection_id AND a.owner_id=o.owner_id
            WHERE o.owner_id=#{owner} AND o.source_turn=#{turn} AND o.state='RETURNED' AND o.kind='CALL'
              AND a.version=o.revision AND a.status='READY' AND a.id<>#{connection}
              AND a.name=#{name} AND o.payload::jsonb->>'tool'=#{tool}
              AND o.payload::jsonb->'arguments'=CAST(#{args} AS jsonb)
            """)
    List<String> previousAccounts(String owner,UUID turn,UUID connection,String name,String tool,String args);

    record Evidence(String source,String tool,OffsetDateTime received,String data) {}

    record AnalysisRead(String source,String tool,OffsetDateTime received,String data,String paths) {}

    default Optional<Evidence> evidence(String owner,UUID turn,UUID id) {
        return analysisRead(owner,turn,id).flatMap(AnalysisFields::restrict);
    }

    // Only a result already delivered to this turn. Never reopen hidden, reviewed or stale operation bodies.
    @Select("""
            SELECT tc.receipt->>'source' AS source,tc.receipt->>'tool' AS tool,o.changed_at AS received,
                   (tc.receipt->'data')::text AS data, paths.allowed
            FROM connector_current_operation o
            JOIN conversation_tool_call tc ON tc.operation_id=o.id
            JOIN app_connection a ON a.id=o.connection_id AND a.owner_id=o.owner_id
            JOIN conversation_turn t ON t.id=tc.turn_id AND t.id=o.source_turn
            CROSS JOIN LATERAL (
                SELECT jsonb_agg(DISTINCT field)::text allowed
                FROM finance_current_rights r, jsonb_array_elements_text(r.policy->'fields') field
                WHERE r.owner_id=o.owner_id AND r.connection_id=a.id AND r.connection_version=a.version
                  AND r.dataset=o.payload::jsonb->>'tool'
                  AND r.policy#>>'{permissions,READ,OWNER_WEB}'='ALLOW'
                  AND r.policy#>>'{permissions,CALCULATE,OWNER_WEB}'='ALLOW'
                  AND r.policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
                  AND r.policy->'permissions'->'MODEL'->>(t.provider||'/'||t.model)='ALLOW'
            ) paths
            WHERE o.id=#{id} AND o.owner_id=#{owner} AND o.source_turn=#{turn} AND paths.allowed IS NOT NULL
              AND o.kind='CALL' AND o.state='RETURNED' AND tc.state='SUCCEEDED'
              AND t.entry IN ('MAIN','CHAT')
              AND NOT EXISTS(SELECT FROM connector_operation r WHERE r.id=o.id AND r.review_turn IS NOT NULL)
              AND NOT EXISTS(SELECT FROM channel_thread WHERE owner_conversation_id=o.conversation_id)
              AND NOT EXISTS(SELECT FROM channel_owner_entry WHERE turn_id=t.id)
              AND tc.receipt->'data'=o.result::jsonb AND tc.receipt->>'tool'=o.payload::jsonb->>'tool'
              AND tc.receipt->>'source'=o.payload::jsonb->>'name'
              AND a.status='READY' AND a.version=o.revision
              AND tc.receipt->>'requestId'=o.id::text
            """)
    Optional<AnalysisRead> analysisRead(String owner,UUID turn,UUID id);

    @Select(OPS+" AND id=#{id} FOR UPDATE")
    Optional<Operation> lockOperation(String owner, UUID id);

    // Pin both keys. Otherwise PostgreSQL can check each turn's memory visibility
    // before joining the requested operation to its actual source turn.
    String CURRENT = "(SELECT true FROM connector_current_operation cur WHERE cur.id=o.id AND cur.source_turn=o.source_turn LIMIT 1) IS TRUE";
    String PENDING = "state='PENDING' AND " + CURRENT;

    @Select("""
            SELECT EXISTS (SELECT FROM connector_operation WHERE review_turn=#{turn}
              AND connection_id=#{connection} AND revision=#{revision}
              AND ((state='RETURNED' AND #{read}) OR (state='CANCELLED' AND payload::jsonb->>'id'=#{key})))
            """)
    boolean continuationAllowed(UUID turn,UUID connection,long revision,String key,boolean read);

    @Select("SELECT EXISTS (SELECT FROM connector_operation WHERE review_turn=#{turn} AND state='PENDING' AND review_version=changed_at)")
    boolean hasReview(UUID turn);

    @Update("UPDATE connector_operation SET review_turn=NULL,review_version=NULL WHERE review_turn=#{turn} AND state='PENDING'")
    void ignoreReview(UUID turn);

    String REPLY = """
            AND o.review_turn=#{reply} AND o.review_version=o.changed_at AND o.kind='CALL'
            AND EXISTS (SELECT FROM channel_owner_entry e JOIN conversation_turn t ON t.id=e.turn_id
                WHERE e.turn_id=#{reply} AND e.allowed AND t.state='RUNNING' AND t.conversation_id=o.conversation_id)
            AND NOT EXISTS (SELECT FROM conversation_tool_call WHERE turn_id=#{reply}
                AND tool='connector_decide' AND state='SUCCEEDED')
            AND channel_reply_memory_current(#{reply})
            """;

    @Select(OPS+" AND "+PENDING+" "+REPLY+" ORDER BY created_at,id")
    List<Operation> reviews(String owner,UUID reply);

    @Select("SELECT EXISTS (SELECT FROM connector_operation o WHERE id=#{id} AND state='PENDING' "+REPLY+")")
    boolean replyCurrent(UUID id,UUID reply);

    @Select("""
            SELECT NOT EXISTS (SELECT FROM connector_operation o JOIN conversation_turn t ON t.id=o.review_turn
                WHERE o.id=#{id} AND t.state<>'COMPLETED')
            """)
    boolean webReviewAllowed(UUID id);

    @Update("UPDATE channel_owner_origin SET review_action=#{action} WHERE turn_id=#{reply} AND initial AND review_action IS NULL")
    void reviewAction(UUID reply,String action);

    @Options(timeout=5)
    @Select("SELECT count(*) FROM connector_operation o WHERE owner_id=#{owner} AND " + PENDING)
    long pendingCount(String owner);

    @Options(timeout=5)
    @Select(OPS+" AND "+PENDING+"""
             AND (CAST(#{conversation} AS uuid) IS NULL OR conversation_id=#{conversation}
            OR EXISTS (SELECT FROM delegated_work w WHERE w.main_id=#{conversation} AND w.worker_id=o.conversation_id))
            ORDER BY created_at DESC
            """)
    List<Operation> pending(String owner, UUID conversation);

    @Select("""
            SELECT EXISTS (SELECT FROM conversation_turn t JOIN conversation_message m ON m.turn_id=t.id
              WHERE t.id=#{turn} AND t.entry IN ('MAIN','CHAT') AND t.resumed_from IS NULL
                AND m.role='user' AND m.sequence<=#{cutoff}
                AND NOT EXISTS (SELECT FROM conversation_message later WHERE later.conversation_id=t.conversation_id
                    AND later.role='user' AND later.sequence>m.sequence)
                AND NOT EXISTS (SELECT FROM conversation_tool_call p WHERE p.turn_id=t.id
                    AND p.tool='propose_message' AND p.state IN ('SKIPPED','FAILED','UNKNOWN'))
                AND NOT EXISTS (SELECT FROM connector_operation WHERE review_turn=t.id)
                AND NOT EXISTS (SELECT FROM connector_operation WHERE receipt_turn=t.id)
                AND NOT EXISTS (SELECT FROM channel_owner_entry WHERE turn_id=t.id AND NOT allowed))
            """)
    boolean ownerInstruction(UUID turn,long cutoff);

    @Select(OPS+"""
            AND connection_id=#{connection} AND revision=#{revision}
            AND (conversation_id=#{conversation} OR (kind='CALL' AND CAST(#{payload} AS jsonb)->>'readOnly'='false'))
            AND kind=#{kind} AND (state IN ('ACTIVE','RETRYING','AUTOMATIC','DISPATCHED','UNKNOWN') OR
                (""" + PENDING + """
                ) OR
                (state='RETURNED' AND (review_turn=#{turn} OR source_turn IN (
                    WITH RECURSIVE chain AS (
                        SELECT id,resumed_from FROM conversation_turn WHERE id=#{turn}
                        UNION
                        SELECT t.id,t.resumed_from FROM conversation_turn t JOIN chain p ON p.resumed_from=t.id
                        WHERE t.conversation_id=#{conversation}
                    ) SELECT id FROM chain
                ))))
            AND payload::jsonb->>'id'=CAST(#{payload} AS jsonb)->>'id'
            AND payload::jsonb->'arguments'=CAST(#{payload} AS jsonb)->'arguments'
            ORDER BY created_at DESC LIMIT 1
            """)
    Optional<Operation> duplicate(Operation proposal);

    // Collapse duplicates in the same response. Across steps, reuse only completed automatic reads
    // under unchanged instructions, with no possible intervening application write.
    @Select(OPS+"""
            AND source_turn=#{turn} AND connection_id=#{connection} AND revision=#{revision} AND kind='CALL'
            AND payload::jsonb->>'id'=CAST(#{payload} AS jsonb)->>'id'
            AND payload::jsonb->'arguments'=CAST(#{payload} AS jsonb)->'arguments'
            AND EXISTS (SELECT 1 FROM conversation_tool_call prev JOIN conversation_tool_call proposed
                ON prev.turn_id=proposed.turn_id AND prev.access_version=proposed.access_version
                WHERE prev.operation_id=o.id AND proposed.operation_id=#{id}
                AND (prev.step=proposed.step OR (
                    prev.step<proposed.step AND prev.state='SUCCEEDED' AND o.state='RETURNED'
                    AND o.payload::jsonb->>'readOnly'='true'
                    AND NOT EXISTS (SELECT FROM conversation_message m WHERE m.conversation_id=o.conversation_id
                        AND m.role='user' AND m.sequence>o.cutoff)
                    AND o.payload::jsonb->>'risk' IS DISTINCT FROM 'REVIEW'
                    AND CAST(#{payload} AS jsonb)->>'fresh' IS NULL
                    AND NOT EXISTS (SELECT FROM connector_operation w WHERE w.source_turn=o.source_turn
                        AND w.kind='CALL' AND w.changed_at>=o.created_at AND w.payload::jsonb->>'readOnly' IS DISTINCT FROM 'true')
                )))
            ORDER BY created_at DESC LIMIT 1
            """)
    Optional<Operation> existingRead(Operation proposal);

    String LOG = """
            SELECT id,owner_id,conversation_id,source_turn,cutoff,connection_id,revision,kind,
              jsonb_build_object('name',payload::jsonb->>'name','tool',payload::jsonb->>'tool',
              'intervalSeconds',payload::jsonb->'intervalSeconds')::text AS payload,
              state,detail,NULL::text AS result,resume,created_at,last_hash,tick,follow_pages,checked_at,
              lower(last_gap),upper(last_gap),gmail_history,gmail_history_id
            FROM connector_operation WHERE owner_id=#{owner}
            """;
    @Select(LOG+"""
            AND (state='UNKNOWN' OR id IN (SELECT id FROM connector_operation WHERE owner_id=#{owner} ORDER BY created_at DESC LIMIT 80))
            ORDER BY created_at DESC
            """)
    List<Operation> history(String owner);

    @Select(LOG+" AND state IN ('ACTIVE','RETRYING') ORDER BY created_at DESC")
    List<Operation> watches(String owner);

    @Update("""
            UPDATE connector_operation SET state=#{state},detail=#{detail},changed_at=now(),
              result=#{result},resume=#{resume},due_at=CASE WHEN #{state}='ACTIVE' THEN now() END
            WHERE id=#{id} AND state=#{expected}
            """)
    int transition(UUID id,String expected,String state,String detail,String result,boolean resume);

    @Select("SELECT EXISTS (SELECT FROM connector_current_operation WHERE id=#{id} AND source_turn=#{turn} AND owner_id=#{owner})")
    boolean current(Operation row);

    @Update("UPDATE connector_operation SET receipt_turn=#{turn} WHERE id=#{id}")
    void receipt(UUID id, UUID turn);

    @Select(OPS+" AND resume ORDER BY changed_at LIMIT 32")
    List<Operation> waiting(String owner);

    @Update("UPDATE connector_operation SET resume=false WHERE id=#{id} AND resume")
    int consumed(UUID id);

    String RECOVERABLE = "state IN ('AUTOMATIC','DISPATCHED') AND now()-interval '3 minutes' > changed_at";
    String DUE = "state IN ('ACTIVE','RETRYING') AND now() >= due_at";
    String JOB_OWNERS = """
            <script>
            SELECT DISTINCT owner_id FROM connector_operation WHERE owner_id IN
            <foreach collection="owners" item="owner" open="(" separator="," close=")">#{owner}</foreach>
            AND
            """;

    @Select(JOB_OWNERS + "(resume OR (" + RECOVERABLE + ") OR (" + DUE + "))</script>")
    Set<String> runnableOwners(Set<String> owners);

    @Select(JOB_OWNERS + "state='PENDING'</script>")
    Set<String> pendingOwners(Set<String> owners);

    @Options(timeout=5)
    @Update("""
            UPDATE connector_operation o SET state='EXPIRED',detail='原指令已变更或过期',changed_at=now(),result=NULL
            WHERE owner_id=#{owner} AND state='PENDING' AND NOT
            """ + CURRENT)
    void expire(String owner);

    @Update("""
            UPDATE connector_operation SET state=CASE WHEN state='AUTOMATIC' THEN 'FAILED' ELSE 'UNKNOWN' END,
                resume=(state='DISPATCHED'),
                detail=CASE WHEN state='AUTOMATIC' THEN '派发前中断' ELSE '提交中断，先核对外部记录' END,changed_at=now()
            WHERE owner_id=#{owner} AND
            """ + RECOVERABLE)
    void recover(String owner);

    @Insert("INSERT INTO connector_read VALUES(#{operation},#{connection},#{revision}) ON CONFLICT DO NOTHING")
    void read(UUID operation,UUID connection,long revision);

    @Select(OPS+" AND "+DUE+" ORDER BY due_at LIMIT 16")
    List<Operation> due(String owner);

    @Update("""
            UPDATE connector_operation SET state='ACTIVE', follow_pages=#{pages},gmail_history=#{history}, changed_at=now(), due_at=now(),
              detail='已同意定期查询，等待首次检查'
            WHERE id=#{id} AND state='PENDING' AND kind='WATCH'
            """)
    int startWatch(UUID id, boolean pages,boolean history);

    @Update("""
            UPDATE connector_operation SET due_at=now()+interval '3 minutes', tick=tick+1
            WHERE id=#{id} AND tick=#{tick} AND
            """ + DUE)
    int claim(UUID id,long tick);

    @Update("""
            UPDATE connector_operation SET state=#{state},detail=#{detail},changed_at=now(),last_hash=#{hash},result=#{result},
              gmail_history_id=coalesce(#{historyId,jdbcType=VARCHAR},gmail_history_id),
              checked_at=CASE WHEN #{state}='ACTIVE' THEN now() ELSE checked_at END,
              last_gap=CASE WHEN #{state}='ACTIVE' AND checked_at IS NOT NULL
                  AND (state='RETRYING' OR now() >= checked_at + 2*make_interval(secs=>#{seconds}))
                THEN tstzrange(checked_at, now()) ELSE last_gap END,
              due_at=now()+make_interval(secs=>#{seconds})
            WHERE id=#{id} AND tick=#{tick} AND state IN ('ACTIVE','RETRYING')
            """)
    int sampled(UUID id,long tick,String state,String detail,String hash,String result,int seconds,String historyId);
}
