-- Legacy single-route callers must fail closed if a future migration relaxes
-- channel_selected_route before they can select a specific account.
CREATE OR REPLACE VIEW channel_route AS
SELECT c.* FROM channel_connection c WHERE c.selected AND NOT EXISTS (
    SELECT FROM channel_connection other
    WHERE other.owner_id=c.owner_id AND other.selected AND other.id<>c.id
);

ALTER TABLE channel_resource ADD COLUMN guidance_revision bigint NOT NULL DEFAULT 0;
CREATE OR REPLACE VIEW channel_thread AS
    SELECT h.* FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id;

-- A work result may be reported long after its MAIN turn, including after
-- re-pairing. Freeze the authorised address in the acceptance transaction.
CREATE TABLE channel_work_destination (
    work_id uuid PRIMARY KEY REFERENCES delegated_work(id) ON DELETE CASCADE,
    connection_id uuid NOT NULL,
    thread_id text NOT NULL,
    subject_id text NOT NULL,
    grant_version bigint NOT NULL,
    origin_event uuid REFERENCES channel_event(id),
    FOREIGN KEY (connection_id,thread_id) REFERENCES channel_resource(connection_id,thread_id)
);

CREATE VIEW channel_work_target AS
SELECT w.id AS work_id,c.id AS connection_id,coalesce(e.thread_id,l.thread_id) AS thread_id,
       l.subject_id,c.version AS grant_version,e.id AS origin_event,main.owner_id,t.turn_id
FROM delegated_work w JOIN conversation main ON main.id=w.main_id
JOIN conversation_tool_call t ON t.operation_id=w.accepted_operation
JOIN channel_route c ON c.owner_id=main.owner_id AND c.enabled
JOIN channel_owner_link l ON l.connection_id=c.id AND l.subject_id IS NOT NULL
JOIN channel_thread h ON h.connection_id=c.id AND h.thread_id=l.thread_id AND h.kind='direct' AND h.available
LEFT JOIN channel_work_origin origin ON origin.work_id=w.id
LEFT JOIN channel_event e ON e.id=origin.event_id
WHERE main.entry='MAIN' AND w.grant_version=main.fixture_tools_version
  AND NOT EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=t.turn_id AND NOT u.allowed)
  AND (origin.event_id IS NULL OR (e.connection_id=c.id AND e.grant_version=c.version
       AND EXISTS(SELECT FROM channel_owner_request r WHERE r.id=e.id)));

-- Only a still-valid original channel entry proves the old destination.
-- Do not infer a destination for legacy Web assignments from today's pairing.
INSERT INTO channel_work_destination
SELECT work_id,connection_id,thread_id,subject_id,grant_version,origin_event
FROM channel_work_target b
WHERE EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=b.turn_id AND u.allowed);

CREATE VIEW channel_current_work_destination AS
SELECT t.* FROM channel_work_target t JOIN channel_work_destination b
    USING (work_id,connection_id,thread_id,subject_id,grant_version)
WHERE t.origin_event IS NOT DISTINCT FROM b.origin_event;

-- Only the oldest waiting operation for an address competes for a poll slot.
-- A dispatch in flight holds the address. UNKNOWN operations are only
-- reconciled by their original keys and cannot hold the queue indefinitely.
CREATE VIEW channel_outbox_head AS
SELECT DISTINCT ON (connection_id,thread_id) connection_id,thread_id,operation
FROM (
    SELECT connection_id,coalesce(private_thread_id,thread_id) AS thread_id,id AS operation,
           send_state='DISPATCHED' AS in_flight,decision_at AS since
    FROM channel_event WHERE send_state IN ('QUEUED','DISPATCHED')
    UNION ALL
    SELECT connection_id,thread_id,id,state='DISPATCHED',created_at
    FROM channel_work_notice WHERE state IN ('QUEUED','DISPATCHED')
    UNION ALL
    SELECT n.connection_id,h.thread_id,n.id,n.state='DISPATCHED',n.created_at FROM conversation_notice n
    JOIN channel_resource h ON h.connection_id=n.connection_id AND h.conversation_id=n.target
    WHERE n.state IN ('READY','DISPATCHED')
) waiting ORDER BY connection_id,thread_id,in_flight DESC,since,operation;
