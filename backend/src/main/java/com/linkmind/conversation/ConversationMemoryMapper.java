package com.linkmind.conversation;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;
import java.util.UUID;

@Mapper
interface ConversationMemoryMapper {
    @Select("""
            SELECT CAST(#{source} AS uuid) AS source_id,#{quote} AS quote,CAST(#{revision} AS integer) AS revision,
                   #{pending} AS pending,r.source_version,r.start_offset,r.end_offset
            FROM memory_resolve_reference(#{owner},#{source},#{quote}) r
            """)
    ConversationStore.MemoryCitation locateCitation(String owner,UUID source,String quote,Integer revision,boolean pending);

    @Select("""
            SELECT EXISTS (SELECT FROM conversation_message m
              WHERE m.turn_id=#{turn} AND m.role='user'
                AND m.id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{messages} AS jsonb)))
                AND NOT EXISTS (SELECT FROM delegated_work_message w WHERE w.id=m.client_message_id)
                AND NOT EXISTS (SELECT FROM delegated_work_input w WHERE w.message_id=m.id))
            """)
    boolean hasUserInstruction(@Param("turn") UUID turn, @Param("messages") String messages);

    @Select("""
            SELECT p.source_id,p.quote,p.revision,#{pending} AS pending,p.source_version,NULL::integer AS start_offset,NULL::integer AS end_offset
            FROM conversation c JOIN memory_item i ON i.owner_id=c.owner_id
            JOIN memory_context_passage p ON p.item_id=i.id
            WHERE c.id=#{conversation} AND c.entry IN ('MAIN','CHAT') AND i.id=#{item}
              AND p.revision=#{revision} AND p.cited
              AND memory_origin_passage_visible(c.owner_id,p.source_id,p.source_version,p.quote)
            ORDER BY p.source_id,p.quote
            """)
    List<ConversationStore.MemoryCitation> reviewCitations(UUID conversation,UUID item,int revision,boolean pending);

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

    @Update("UPDATE conversation_tool_call SET memory_version=#{version} WHERE operation_id=#{operation}")
    void markTool(@Param("operation") UUID operation, @Param("version") long version);

    @Select("""
            WITH material AS MATERIALIZED (
                SELECT op.operation_id FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)) requested
                JOIN conversation_tool_call op ON op.operation_id=requested.value::uuid
                WHERE op.memory_version IS NOT NULL AND EXISTS (SELECT FROM conversation c WHERE c.id=#{conversation})
            )
            SELECT NOT EXISTS (SELECT FROM material WHERE NOT conversation_memory_operation_current(operation_id) OR NOT wechat_group_memory_current(operation_id))
            """)
    boolean currentOperations(@Param("conversation") UUID conversation, @Param("operations") String operations);

    // Resolve the requested operation IDs before evaluating the receipt validity function.
    // Evaluating it on the tool table before the join can revalidate other turns on every poll.
    @Select("""
            WITH material AS MATERIALIZED (
                SELECT op.operation_id FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)) requested
                JOIN conversation_tool_call op ON op.operation_id=requested.value::uuid
                WHERE op.memory_version IS NOT NULL
            )
            SELECT operation_id FROM material WHERE NOT conversation_memory_operation_current(operation_id) OR NOT wechat_group_memory_current(operation_id)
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

    @Update("UPDATE conversation_tool_call SET memory_target_period=CAST(#{period} AS jsonb) WHERE operation_id=#{operation}")
    void recordPeriod(@Param("operation") UUID operation, @Param("period") String period);

    @Insert("""
            INSERT INTO conversation_memory_material(message_id,operation_id)
            SELECT #{message}, operation_id FROM (
                SELECT d.operation_id FROM conversation_memory_material d
                  WHERE d.message_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{messages} AS jsonb)))
                UNION
                SELECT op.operation_id FROM conversation_tool_call op WHERE op.memory_version IS NOT NULL
                  AND op.operation_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)))
            ) material ON CONFLICT DO NOTHING
            """)
    void recordMaterial(@Param("message") UUID message,@Param("messages") String messages,@Param("operations") String operations);

    @Insert("""
            INSERT INTO conversation_memory_material(message_id,operation_id)
            SELECT #{message}, operation_id FROM conversation_memory_material WHERE message_id=#{source}
            ON CONFLICT DO NOTHING
            """)
    void copyMaterial(@Param("message") UUID message, @Param("source") UUID source);

    @Update("""
            UPDATE conversation_message dst SET memory_version=(
                SELECT min(version) FROM (
                    SELECT m.memory_version AS version FROM conversation_message m
                    WHERE m.id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{messages} AS jsonb)))
                    UNION ALL
                    SELECT op.memory_version FROM conversation_tool_call op
                    WHERE op.operation_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{operations} AS jsonb)))
                ) dependencies)
            WHERE dst.id=#{message}
            """)
    void markReply(@Param("message") UUID message,@Param("messages") String messages,@Param("operations") String operations);

    @Update("""
            UPDATE conversation_message copied SET memory_version=original.memory_version,
                fork_source_id=coalesce(original.fork_source_id,original.id)
            FROM conversation_message original WHERE copied.id=#{copy} AND original.id=#{original}
            """)
    void markFork(@Param("copy") UUID copy, @Param("original") UUID original);

    @Update("""
            UPDATE conversation_message selected SET memory_version=original.memory_version
            FROM conversation_message original WHERE selected.id=#{message} AND original.id=#{source}
            """)
    void markQuote(@Param("message") UUID message, @Param("source") UUID source);
}
