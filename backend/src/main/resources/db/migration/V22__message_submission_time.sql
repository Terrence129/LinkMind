ALTER TABLE conversation_message ADD COLUMN submitted_at timestamptz;
UPDATE conversation_message m SET submitted_at = t.created_at FROM conversation_turn t WHERE m.turn_id = t.id;
ALTER TABLE conversation_message ALTER COLUMN submitted_at SET DEFAULT now();
ALTER TABLE conversation_message ALTER COLUMN submitted_at SET NOT NULL;

CREATE OR REPLACE VIEW memory_user_source AS
SELECT c.owner_id, m.id AS source_id, m.turn_id, m.conversation_id, m.submitted_at AS occurred_at,
       m.text AS original, md5(m.text) AS source_version
FROM conversation_message m
JOIN conversation_turn t ON t.id=m.turn_id
JOIN conversation_available c ON c.id=m.conversation_id
WHERE c.entry IN ('CHAT','MAIN') AND m.role='user' AND btrim(m.text)<>''
  AND m.model_step IS NOT NULL AND t.reason IS DISTINCT FROM 'FORK_SEED'
  AND m.required_tool_result IS NULL
  AND NOT EXISTS (SELECT FROM conversation_quote q WHERE q.message_id=m.id)
  AND NOT EXISTS (SELECT FROM delegated_work_message w WHERE w.id=m.client_message_id)
  AND NOT EXISTS (SELECT FROM delegated_work_input w WHERE w.message_id=m.id);
