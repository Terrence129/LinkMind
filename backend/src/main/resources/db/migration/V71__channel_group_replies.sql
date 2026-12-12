ALTER TABLE channel_resource ADD COLUMN natural_replies boolean NOT NULL DEFAULT false
    CHECK (NOT natural_replies OR kind='group');
CREATE OR REPLACE VIEW channel_thread AS
    SELECT h.* FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id;

-- Keep the original reason for admission through questions, restarts and dispatch.
-- Legacy events still require a direct message or an explicit group mention.
ALTER TABLE channel_event
    ADD COLUMN trigger_kind text CHECK (trigger_kind IN ('DIRECT','MENTION','QUOTE','FOLLOW_UP','OBSERVE')),
    ADD COLUMN reference_server_id text,
    ADD CHECK (trigger_kind NOT IN ('QUOTE','FOLLOW_UP') OR reference_server_id IS NOT NULL),
    ADD CHECK (NOT owner_addressed OR trigger_kind IS NULL OR trigger_kind='MENTION');

CREATE INDEX channel_group_receipt ON channel_event(connection_id,thread_id,server_id)
    WHERE send_state='ACCEPTED';
CREATE INDEX channel_group_stop ON channel_event(connection_id,thread_id,decision_at)
    WHERE decision='IGNORE';

-- Only evidence of public speech. A private handoff, draft, failed send or human
-- message from the same account cannot become the assistant's quoted reply.
CREATE VIEW channel_group_speech AS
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
       coalesce(m.text,t.title || E'\n' || d.text)
FROM channel_work_notice w LEFT JOIN conversation_message m ON m.id=w.reply_id
LEFT JOIN delegated_work_message d ON d.id=w.work_message_id LEFT JOIN delegated_work t ON t.id=d.work_id
WHERE w.state='ACCEPTED' AND w.origin_event IS NOT NULL;

-- The same outbox can carry a private question. The source turn identifies
-- that particular question even if the same event needs another decision.
ALTER TABLE channel_work_notice
    ADD COLUMN question_event uuid REFERENCES channel_event(id),
    DROP CONSTRAINT channel_work_notice_check,
    ADD CHECK (
        (question_event IS NULL AND (
            (work_message_id IS NOT NULL AND work_message_id=id AND reply_id IS NULL)
            OR (work_message_id IS NULL AND reply_id IS NOT NULL AND reply_id=id AND origin_event IS NOT NULL)))
        OR (question_event IS NOT NULL AND work_message_id IS NULL AND reply_id IS NULL AND origin_event IS NULL
            AND id=source_turn_id));
