-- Only quotes selected explicitly by the reviewer are additional user-facing citations.
-- Existing context passages already participate in V34 validity checks.
ALTER TABLE memory_context_passage ADD COLUMN cited boolean NOT NULL DEFAULT false;

-- Historical review pages were not retained. For legacy paraphrases, use the source turn
-- as the conservative boundary. Recover the original passages before applying current
-- visibility: a previously forgotten fragment must already make its dependent item unusable.
WITH legacy AS MATERIALIZED (
    SELECT DISTINCT i.owner_id,r.item_id,r.revision,j.turn_id
    FROM memory_revision r JOIN memory_item i ON i.id=r.item_id
    JOIN memory_evidence e USING(item_id,revision)
    LEFT JOIN conversation_message m ON m.id=e.source_id
    JOIN memory_dream_job j ON j.turn_id=coalesce(m.turn_id,e.source_id) AND j.owner_id=i.owner_id
    WHERE NOT e.confirmation AND NOT EXISTS (SELECT FROM memory_evidence direct
        WHERE direct.item_id=r.item_id AND direct.revision=r.revision AND NOT direct.confirmation
          AND strpos(direct.quote,r.statement)>0)
      AND NOT EXISTS (SELECT FROM conversation_tool_call op WHERE op.turn_id=j.turn_id
          AND op.tool IN ('memory_save','memory_revise') AND op.receipt->>'itemId'=r.item_id::text
          AND op.receipt->>'revision'=r.revision::text)
), source_text AS (
    SELECT l.item_id,l.revision,m.id AS source_id,md5(m.text) AS source_version,m.text AS original
    FROM legacy l JOIN conversation_message m ON m.turn_id=l.turn_id AND m.role='user' AND m.model_step IS NOT NULL
    JOIN conversation c ON c.id=m.conversation_id AND c.owner_id=l.owner_id AND c.entry IN ('MAIN','CHAT')
    WHERE m.required_tool_result IS NULL
      AND NOT EXISTS (SELECT FROM conversation_quote q WHERE q.message_id=m.id)
      AND NOT EXISTS (SELECT FROM delegated_work_message w WHERE w.id=m.client_message_id)
      AND NOT EXISTS (SELECT FROM delegated_work_input w WHERE w.message_id=m.id)
    UNION ALL
    SELECT l.item_id,l.revision,s.id,e.source_version,s.body FROM legacy l
    JOIN memory_social_event s ON s.id=l.turn_id
    JOIN memory_evidence e ON e.item_id=l.item_id AND e.revision=l.revision AND e.source_id=s.id
)
INSERT INTO memory_context_passage(item_id,revision,source_id,source_version,quote,quote_hash)
SELECT item_id,revision,source_id,source_version,btrim(part),sha256(convert_to(btrim(part),'UTF8'))
FROM source_text CROSS JOIN LATERAL regexp_split_to_table(original,E'(?<=[。！？；.!?;])|[\r\n]+') part
WHERE btrim(part)<>'' ON CONFLICT DO NOTHING;
