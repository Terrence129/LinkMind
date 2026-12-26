package com.linkmind.conversation.memory;

import com.linkmind.conversation.session.ConversationHistory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;
import java.util.UUID;

@Mapper
public interface ConversationMemoryMapper {
    @Insert("""
        INSERT INTO conversation_background(message_id,item_id,revision)
        SELECT #{message}, item_id, revision FROM conversation_background
            WHERE NOT independent AND message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{inputs} AS jsonb)))
        UNION
        SELECT #{message}, "itemId", revision FROM jsonb_to_recordset(CAST(#{refs} AS jsonb))
            AS ref("itemId" uuid,revision int)
        ON CONFLICT DO NOTHING
        """)
    void recordBackground(UUID message,String inputs,String refs);

    @Update("""
        UPDATE conversation_background b SET independent=true
        FROM conversation_message m
        WHERE b.message_id=m.id AND m.id=#{message} AND m.turn_id=#{turn}
          AND m.role='assistant' AND m.text=#{verifiedText}
          AND NOT EXISTS (SELECT FROM conversation_tool_call WHERE turn_id=#{turn})
          AND NOT EXISTS (SELECT FROM conversation_message other
              WHERE other.turn_id=m.turn_id AND other.role='assistant' AND other.id<>m.id)
        """)
    void markIndependent(UUID turn,UUID message,String verifiedText);

    @Select("""
        SELECT NOT EXISTS (SELECT FROM jsonb_to_recordset(CAST(#{refs} AS jsonb)) AS ref("itemId" uuid,revision int)
          WHERE NOT EXISTS (SELECT FROM memory_current_background b WHERE b.owner_id=#{owner}
            AND b.item_id=ref."itemId" AND b.revision=ref.revision))
        """)
    boolean backgroundCurrent(String owner,String refs);

    @Select("""
            SELECT CAST(#{source} AS uuid) AS source_id,#{quote} AS quote,CAST(#{revision} AS integer) AS revision,
                   #{pending} AS pending,r.source_version,r.start_offset,r.end_offset
            FROM memory_resolve_reference(#{owner},#{source},#{quote}) r
            """)
    ConversationHistory.MemoryCitation locateCitation(String owner,UUID source,String quote,Integer revision,boolean pending);

    @Select("""
            SELECT EXISTS (SELECT FROM conversation_message m
              WHERE m.turn_id=#{turn} AND m.role='user'
                AND m.id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{messages} AS jsonb)))
                AND NOT EXISTS (SELECT FROM delegated_work_message w WHERE w.id=m.client_message_id)
                AND NOT EXISTS (SELECT FROM delegated_work_input w WHERE w.message_id=m.id))
            """)
    boolean hasUserInstruction(UUID turn, String messages);

    @Select("""
            SELECT p.source_id,p.quote,p.revision,#{pending} AS pending,p.source_version,NULL::integer AS start_offset,NULL::integer AS end_offset
            FROM conversation c JOIN memory_item i ON i.owner_id=c.owner_id
            JOIN memory_context_passage p ON p.item_id=i.id
            WHERE c.id=#{conversation} AND c.entry IN ('MAIN','CHAT') AND i.id=#{item}
              AND p.revision=#{revision} AND p.cited
              AND memory_origin_passage_visible(c.owner_id,p.source_id,p.source_version,p.quote)
            ORDER BY p.source_id,p.quote
            """)
    List<ConversationHistory.MemoryCitation> reviewCitations(UUID conversation,UUID item,int revision,boolean pending);

    @Select("""
            WITH requested AS MATERIALIZED (
                SELECT op.operation_id,op.tool,db.result,c.owner_id
                FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)) ids
                JOIN conversation_tool_call op ON op.operation_id=ids.value::uuid
                JOIN conversation_turn t ON t.id=op.turn_id JOIN conversation c ON c.id=t.conversation_id
                JOIN memory_operation db ON db.owner_id=c.owner_id AND db.operation_id=op.operation_id
                WHERE c.entry IN ('MAIN','CHAT') AND op.state='SUCCEEDED'
                  AND db.fingerprint IS NOT NULL AND db.result=op.receipt AND db.result->>'status'='SUCCEEDED'
            )
            SELECT op.operation_id,
                   CASE WHEN op.tool='memory_forget' THEN 'FORGET'
                        WHEN op.tool='memory_save' OR (op.tool='memory_confirm' AND r.base_revision=0) THEN 'ADD'
                        ELSE 'UPDATE' END AS kind,
                   r.item_id,r.revision,CASE WHEN #{includeText} THEN r.statement END AS text
            FROM requested op LEFT JOIN memory_supported_revision r ON r.owner_id=op.owner_id
                AND r.item_id=(op.result->>'itemId')::uuid AND r.revision=(op.result->>'revision')::integer
                AND r.state='PUBLISHED'
            WHERE (op.tool='memory_forget' AND coalesce(op.result->>'itemId',op.result->>'sourceId') IS NOT NULL)
               OR (r.item_id IS NOT NULL AND (
                   op.tool IN ('memory_save','memory_revise','memory_confirm')
                   OR (op.tool='memory_support' AND op.result->>'evidenceAdded'='true' AND EXISTS (
                       SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision
                         AND e.source_id=(op.result->>'sourceId')::uuid AND e.source_version=op.result->>'sourceVersion'
                         AND memory_origin_passage_visible(op.owner_id,e.source_id,e.source_version,e.quote)
                   ))
               ))
            """)
    List<MemoryActivity.Write> memoryActivityWrites(String operations, boolean includeText);

    @Select("""
            SELECT e.source_id,e.quote,e.revision,false AS pending,ref.source_version,ref.start_offset,ref.end_offset
            FROM memory_item i JOIN memory_evidence e ON e.item_id=i.id
            CROSS JOIN LATERAL memory_resolve_reference(i.owner_id,e.source_id,e.quote) ref
            WHERE i.owner_id=#{owner} AND i.id=#{item} AND NOT i.forgotten AND e.revision=#{revision}
              AND ref.source_version=e.source_version
            ORDER BY e.confirmation,e.source_id,ref.start_offset LIMIT 12
            """)
    List<ConversationHistory.MemoryCitation> memoryActivityWriteCitations(String owner, UUID item, int revision);

    record CitedText(UUID messageId, String text) {}

    @Select("""
            SELECT DISTINCT d.message_id,part.text FROM conversation_memory_material d
            JOIN conversation_tool_call op ON op.operation_id=d.operation_id
            CROSS JOIN LATERAL (
                SELECT value->>'statement' AS text FROM jsonb_array_elements(op.receipt->'revisions')
                UNION ALL SELECT value->>'quote' FROM jsonb_array_elements(op.receipt->'history')
                UNION ALL SELECT p->>'statement' FROM jsonb_array_elements(op.receipt->'history') h
                    CROSS JOIN LATERAL jsonb_array_elements(h->'laterApplicableRevisions') p
            ) part
            WHERE d.message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{messages} AS jsonb)))
              AND op.state='SUCCEEDED' AND op.tool IN ('memory_search','memory_get','memory_list') AND part.text IS NOT NULL
            """)
    List<CitedText> citedText(@Param("messages") String messages);

    @Select("SELECT memory_record_conversation_origins(#{owner},#{item},#{revision},CAST(#{messages} AS jsonb),CAST(#{operations} AS jsonb))")
    String recordRevisionOrigins(String owner,UUID item,int revision,String messages,String operations);

    @Update("UPDATE conversation_tool_call SET memory_version=#{version}, memory_target_period=CAST(#{period} AS jsonb) WHERE operation_id=#{operation}")
    void markTool(UUID operation, long version, String period);

    @Select("""
            WITH requested AS MATERIALIZED (
                SELECT value::uuid AS operation_id FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb))
            ), material AS MATERIALIZED (
                SELECT op.operation_id FROM requested JOIN conversation_tool_call op USING (operation_id)
                WHERE op.memory_version IS NOT NULL AND EXISTS (SELECT FROM conversation c WHERE c.id=#{conversation})
            )
            SELECT operation_id FROM material
            WHERE NOT conversation_memory_operation_current(operation_id) OR NOT channel_group_memory_current(operation_id)
            UNION SELECT operation_id FROM requested JOIN connector_stale_read USING (operation_id)
            UNION SELECT operation_id FROM requested JOIN channel_stale_read USING (operation_id)
            UNION SELECT operation_id FROM requested JOIN stale_delivery_preference USING (operation_id)
            UNION SELECT op.operation_id FROM requested JOIN conversation_tool_call op USING (operation_id)
                WHERE op.state='SUCCEEDED' AND (
                    op.tool='read_work' AND NOT work_read_current(op.operation_id)
                    OR op.tool IN ('accept_recurring_work','manage_schedule','manage_work')
                    AND op.receipt->'sources' IS NOT NULL AND NOT work_scope_receipt_current(op.operation_id))
            """)
    java.util.Set<UUID> staleOperations(UUID conversation, String operations);

    // Resolve the requested operation IDs before evaluating the receipt validity function.
    // Evaluating it on the tool table before the join can revalidate other turns on every poll.
    @Select("""
            WITH material AS MATERIALIZED (
                SELECT op.operation_id,op.memory_version FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)) requested
                JOIN conversation_tool_call op ON op.operation_id=requested.value::uuid
                WHERE op.memory_version IS NOT NULL OR op.tool IN ('memory_search','memory_get','memory_list')
            )
            SELECT operation_id FROM material WHERE memory_version IS NULL
              OR NOT conversation_memory_operation_current(operation_id) OR NOT channel_group_memory_current(operation_id)
            UNION SELECT operation_id FROM connector_stale_read WHERE operation_id IN
                (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)))
            UNION SELECT operation_id FROM channel_stale_read WHERE operation_id IN
                (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)))
            UNION SELECT op.operation_id FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)) requested
                JOIN conversation_tool_call op ON op.operation_id=requested.value::uuid
                WHERE op.state='SUCCEEDED' AND (
                    op.tool='read_work' AND NOT work_read_current(op.operation_id)
                    OR op.tool IN ('accept_recurring_work','manage_schedule','manage_work')
                    AND op.receipt->'sources' IS NOT NULL AND NOT work_scope_receipt_current(op.operation_id))
            """)
    List<UUID> unavailableOperations(String operations);

    @Select("""
            SELECT EXISTS (SELECT FROM conversation_tool_call op JOIN conversation_model_call mc
              ON mc.turn_id=op.turn_id AND mc.sequence=op.step
              CROSS JOIN LATERAL jsonb_array_elements(op.receipt->'revisions') r
              CROSS JOIN LATERAL (SELECT CAST(#{asOf} AS date)::timestamp AT TIME ZONE (op.receipt->'revisionWindow'->>'timeZone') AS starts,
                       (CAST(#{asOf} AS date)+1)::timestamp AT TIME ZONE (op.receipt->'revisionWindow'->>'timeZone') AS ends) day
              WHERE op.turn_id=#{turn} AND op.tool IN ('memory_get','memory_search') AND op.state='SUCCEEDED'
                AND mc.assistant_message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{visible} AS jsonb)))
                AND op.operation_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)))
                AND conversation_memory_operation_current(op.operation_id)
                AND r->>'state'='PUBLISHED' AND r->>'itemId'=#{item} AND (r->>'revision')::int=#{revision}
                AND (op.receipt->'revisionWindow'->>'from')::timestamptz < day.ends
                AND (op.receipt->'revisionWindow'->>'until')::timestamptz > day.starts
                AND (r->>'validFrom')::timestamptz<day.ends AND (r->>'validUntil' IS NULL OR (r->>'validUntil')::timestamptz>day.starts)
                AND r->>'sourceId'=#{source} AND (strpos(r->>'statement',#{value})>0 OR EXISTS
                    (SELECT FROM jsonb_each_text(r->'fields') f WHERE f.value=#{value})))
            """)
    boolean visibleRevisionValue(UUID turn,String visible,String operations,String item,int revision,String source,java.time.LocalDate asOf,String value);

    @Insert("""
            INSERT INTO conversation_memory_material(message_id,operation_id)
            SELECT #{message}, operation_id FROM conversation_memory_material WHERE message_id=#{source}
            ON CONFLICT DO NOTHING
            """)
    void copyMaterial(UUID message, UUID source);

    @Update("""
            WITH inputs AS MATERIALIZED (
                SELECT id, memory_version FROM conversation_message
                WHERE id IN (SELECT value::uuid FROM jsonb_array_elements_text(#{messages}::jsonb))
            ), tools AS MATERIALIZED (
                SELECT operation_id, memory_version FROM conversation_tool_call WHERE memory_version IS NOT NULL
                AND operation_id IN (SELECT value::uuid FROM jsonb_array_elements_text(#{operations}::jsonb))
            ), material AS (
                INSERT INTO conversation_memory_material(message_id,operation_id)
                SELECT #{message}, operation_id FROM conversation_memory_material WHERE message_id IN (SELECT id FROM inputs)
                UNION SELECT #{message}, operation_id FROM tools
                ON CONFLICT DO NOTHING
            )
            UPDATE conversation_message SET memory_version=(
                SELECT min(memory_version) FROM (
                    SELECT memory_version FROM inputs UNION ALL SELECT memory_version FROM tools
                ) dependencies)
            WHERE id=#{message}
            """)
    void markReply(UUID message, String messages, String operations);

    @Update("""
            UPDATE conversation_message copied SET memory_version=original.memory_version,
                fork_source_id=coalesce(original.fork_source_id,original.id)
            FROM conversation_message original WHERE copied.id=#{copy} AND original.id=#{original}
            """)
    void markFork(UUID copy, UUID original);

    @Update("""
            UPDATE conversation_message selected SET memory_version=original.memory_version
            FROM conversation_message original WHERE selected.id=#{message} AND original.id=#{source}
            """)
    void markQuote(UUID message, UUID source);
}
