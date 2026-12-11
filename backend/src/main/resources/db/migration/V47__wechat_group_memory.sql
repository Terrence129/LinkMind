CREATE FUNCTION wechat_group_memory_feed(turn uuid) RETURNS uuid LANGUAGE sql STABLE AS $$
    SELECT f.id FROM wechat_inbox w
    JOIN wechat_thread h USING (owner_id, thread_id)
    JOIN wechat_connection c USING (owner_id)
    JOIN memory_social_feed f ON f.owner_id=w.owner_id AND f.application='agent-wechat'
        AND f.account_key=c.account_id AND f.channel_key=w.thread_id AND f.active
    WHERE w.turn_id=turn AND h.kind='group' AND h.conversation_id=f.matter_id
$$;

-- Recheck the exact fields used by a group turn before reuse or dispatch.
CREATE FUNCTION wechat_group_memory_current(operation uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM conversation_tool_call op
        JOIN conversation_turn t ON t.id=op.turn_id AND t.entry='WECHAT'
        CROSS JOIN LATERAL jsonb_array_elements(op.receipt->'revisions') field
        WHERE op.operation_id=operation AND op.tool IN ('memory_search','memory_get')
          AND NOT EXISTS (
            SELECT FROM memory_grant g
            JOIN memory_supported_revision r ON r.owner_id=g.owner_id AND r.item_id=g.item_id
            JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
            WHERE g.audience_id=wechat_group_memory_feed(t.id) AND g.purpose='group_reply' AND NOT g.revoked
              AND (g.expires_at IS NULL OR g.expires_at>now())
              AND r.item_id=(field->>'itemId')::uuid AND r.revision=(field->>'revision')::integer
              AND r.fields->>g.field_name=field->>'statement' AND r.state='PUBLISHED'
              AND (g.revision=r.revision OR (g.continuous AND g.revision<=r.revision))
              AND a.starts=(field->>'validFrom')::timestamptz
              AND a.ends IS NOT DISTINCT FROM (field->>'validUntil')::timestamptz
              AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id
                            AND f.source_version=g.source_version)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion h WHERE h.scope='PASSAGE'
                                AND h.owner_id=g.owner_id AND h.source_id=g.source_id)
          )
    )
$$;

CREATE FUNCTION wechat_reply_memory_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM conversation_message m
        JOIN conversation_memory_material d ON d.message_id=m.id
        WHERE m.turn_id=turn AND m.role='assistant'
          AND (NOT conversation_memory_operation_current(d.operation_id)
               OR NOT wechat_group_memory_current(d.operation_id))
    )
$$;
