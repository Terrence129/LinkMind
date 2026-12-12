-- The immutable inbound event, not model output or the paired DM, determines the audience.
-- Legacy PRIVATE decisions keep their original destination, including sends awaiting reconciliation.
CREATE TABLE channel_owner_origin (
    turn_id uuid PRIMARY KEY REFERENCES conversation_turn(id),
    event_id uuid NOT NULL REFERENCES channel_event(id),
    initial boolean NOT NULL
);
CREATE UNIQUE INDEX channel_one_initial ON channel_owner_origin(event_id) WHERE initial;

CREATE OR REPLACE VIEW channel_owner_entry AS
SELECT i.turn_id AS turn_id, coalesce(c.enabled AND c.selected AND c.version=i.grant_version
        AND h.available AND h.kind='direct' AND l.thread_id=i.thread_id AND l.subject_id=i.sender_id
        AND i.send_state IS DISTINCT FROM 'CANCELLED'
        AND NOT EXISTS(SELECT FROM channel_source_change s WHERE s.connection_id=i.connection_id
               AND s.thread_id=i.thread_id AND s.message_id=i.message_id),false) AS allowed
FROM channel_event i JOIN channel_resource h USING (connection_id,thread_id)
JOIN channel_connection c ON c.id=i.connection_id
LEFT JOIN channel_owner_link l ON l.connection_id=i.connection_id
JOIN conversation_turn t ON t.id=i.turn_id
WHERE (i.owner_turn AND t.entry='MAIN') OR h.owner_conversation_id=t.conversation_id
UNION ALL
SELECT i.private_turn_id, EXISTS(SELECT FROM channel_owner_request r WHERE r.private_turn_id=i.private_turn_id)
FROM channel_event i WHERE i.private_turn_id IS NOT NULL
UNION ALL
SELECT o.turn_id, EXISTS (SELECT FROM channel_owner_request r WHERE r.id=o.event_id)
FROM channel_owner_origin o;

-- Reuse the durable notice outbox for asynchronous owner results. An existing notice
-- always remains tied to its work message. A continuation binds to an assistant message.
ALTER TABLE channel_work_notice ADD COLUMN work_message_id uuid REFERENCES delegated_work_message(id),
    ADD COLUMN reply_id uuid REFERENCES conversation_message(id),
    ADD COLUMN origin_event uuid REFERENCES channel_event(id);
UPDATE channel_work_notice SET work_message_id=id;
ALTER TABLE channel_work_notice DROP CONSTRAINT wechat_work_notice_id_fkey,
    ADD CHECK ((work_message_id IS NOT NULL AND work_message_id=id AND reply_id IS NULL)
      OR (work_message_id IS NULL AND reply_id IS NOT NULL AND reply_id=id AND origin_event IS NOT NULL));

CREATE VIEW channel_work_origin AS
SELECT w.id AS work_id, o.event_id FROM delegated_work w
JOIN conversation_tool_call t ON t.operation_id=w.accepted_operation
JOIN channel_owner_origin o ON o.turn_id=t.turn_id;

CREATE INDEX channel_owner_result ON channel_event(connection_id,thread_id,received_at DESC)
    WHERE send_state='ACCEPTED';
