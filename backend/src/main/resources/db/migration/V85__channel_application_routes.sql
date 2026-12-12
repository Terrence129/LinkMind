-- One selected identity per application. Preserve existing rows and every foreign key.
DROP INDEX channel_selected_route;
CREATE UNIQUE INDEX channel_selected_route ON channel_connection(owner_id,application) WHERE selected;
CREATE OR REPLACE VIEW channel_route AS SELECT * FROM channel_connection WHERE selected;

-- The originating private turn decides where its work reports go. A Web turn
-- without a channel origin binds only when exactly one eligible address exists.
CREATE OR REPLACE VIEW channel_work_target AS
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
       AND EXISTS(SELECT FROM channel_owner_request r WHERE r.id=e.id)))
  AND NOT EXISTS (
      SELECT FROM channel_event src
      WHERE (src.turn_id=t.turn_id OR src.private_turn_id=t.turn_id)
        AND src.connection_id<>c.id
  );
