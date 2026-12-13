-- Use the existing origin outbox. An uncertain result can later be resolved,
-- but each state has at most one report, with its own idempotency key.
ALTER TABLE channel_work_notice
    ADD COLUMN delivery_id uuid REFERENCES conversation_notice(id),
    ADD COLUMN delivery_state text,
    ADD COLUMN delivery_text text,
    ADD UNIQUE (delivery_id,delivery_state),
    DROP CONSTRAINT channel_work_notice_check,
    ADD CHECK (
        num_nonnulls(work_message_id,reply_id,question_event,delivery_id)=1
        AND (work_message_id IS NULL OR work_message_id=id)
        AND (reply_id IS NULL OR (reply_id=id AND origin_event IS NOT NULL))
        AND (question_event IS NULL OR (origin_event IS NULL AND id=source_turn_id))
        AND ((delivery_id IS NULL AND delivery_state IS NULL AND delivery_text IS NULL)
          OR (delivery_id IS NOT NULL AND delivery_state IS NOT NULL AND delivery_text IS NOT NULL
            AND delivery_state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','SKIPPED'))));

-- Both enqueue and dispatch must see the same live authority. Existing notices
-- have no reportToOrigin flag, so upgrading never republishes old outcomes.
CREATE VIEW channel_delivery_origin AS
SELECT d.id,d.owner_id,d.source_turn,d.state,e.connection_id,e.thread_id,e.grant_version,o.event_id
FROM conversation_notice d JOIN channel_owner_entry a ON a.turn_id=d.source_turn AND a.allowed
LEFT JOIN channel_owner_origin o ON o.turn_id=d.source_turn AND o.initial
JOIN channel_event e ON e.owner_id=d.owner_id AND (e.id=o.event_id OR (e.owner_turn AND e.turn_id=d.source_turn))
WHERE d.work_id IS NULL AND d.composition->>'reportToOrigin'='true' AND d.state=d.returned_state
  AND e.send_state IN ('QUEUED','DISPATCHED','ACCEPTED','UNKNOWN','FAILED');

CREATE OR REPLACE VIEW channel_group_speech AS
SELECT e.connection_id, e.thread_id, e.server_id, e.checked_at AS accepted_at, e.grant_version,
       coalesce(o.turn_id,e.turn_id) AS source_turn, e.decision_text AS body
FROM channel_event e LEFT JOIN channel_owner_origin o ON o.event_id=e.id AND o.initial
WHERE e.send_state='ACCEPTED' AND e.decision IN ('REPLY','OWNER') AND e.private_turn_id IS NULL
  AND NOT e.owner_turn AND e.decision_text IS NOT NULL
UNION ALL
SELECT n.connection_id,h.thread_id,n.server_id,n.checked_at,n.grant_version,n.target_turn,n.output
FROM conversation_notice n JOIN channel_resource h ON h.conversation_id=n.target AND h.connection_id=n.connection_id
WHERE n.state='ACCEPTED' AND n.mode IN ('SEND','EXACT') AND coalesce(n.composition->>'kind','TEXT')='TEXT'
UNION ALL
SELECT w.connection_id,w.thread_id,w.server_id,w.checked_at,w.grant_version,w.source_turn_id,
       coalesce(w.delivery_text,m.text,t.title || E'\n' || d.text)
FROM channel_work_notice w LEFT JOIN conversation_message m ON m.id=w.reply_id
LEFT JOIN delegated_work_message d ON d.id=w.work_message_id LEFT JOIN delegated_work t ON t.id=d.work_id
WHERE w.state='ACCEPTED' AND w.origin_event IS NOT NULL;
