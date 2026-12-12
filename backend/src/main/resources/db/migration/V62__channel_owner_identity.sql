-- The verified actor and the private reply address have different meanings.
ALTER TABLE channel_owner_link ADD COLUMN subject_id text CHECK (length(subject_id)>0);
-- Only this legacy adapter required the verified direct sender to equal the peer id.
UPDATE channel_owner_link l SET subject_id=l.thread_id
FROM channel_connection c JOIN channel_resource h ON h.connection_id=c.id
WHERE l.connection_id=c.id AND h.thread_id=l.thread_id AND h.kind='direct' AND c.application='wechat';
ALTER TABLE channel_owner_link ADD CONSTRAINT owner_subject_requires_destination
    CHECK (subject_id IS NULL OR thread_id IS NOT NULL);

ALTER TABLE channel_resource ADD COLUMN owner_requests boolean NOT NULL DEFAULT false
    CHECK (NOT owner_requests OR kind='group');
CREATE OR REPLACE VIEW channel_thread AS
    SELECT h.* FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id;

-- Keep one event and one outbound attempt. Its group turn never owns the private answer.
ALTER TABLE channel_event
    ADD COLUMN owner_addressed boolean NOT NULL DEFAULT false,
    ADD COLUMN private_turn_id uuid UNIQUE REFERENCES conversation_turn(id),
    ADD COLUMN private_thread_id text,
    ADD COLUMN private_reply_id uuid REFERENCES conversation_message(id),
    ADD FOREIGN KEY (connection_id,private_thread_id) REFERENCES channel_resource(connection_id,thread_id),
    ADD CHECK ((private_turn_id IS NULL)=(private_thread_id IS NULL)),
    ADD CHECK (private_turn_id IS NULL OR (owner_addressed AND NOT owner_turn
        AND decision IS NOT DISTINCT FROM 'PRIVATE' AND decision_text IS NULL AND private_thread_id<>thread_id)),
    ADD CHECK (private_reply_id IS NULL OR private_turn_id IS NOT NULL);

-- A source can only acquire authority when first received. Re-pairing cannot promote history.
CREATE VIEW channel_owner_request AS
SELECT i.id, i.turn_id, i.private_turn_id, h.conversation_id AS origin, l.thread_id AS destination
FROM channel_event i
JOIN channel_thread h USING (connection_id,thread_id)
JOIN channel_owner_link l ON l.connection_id=i.connection_id AND l.subject_id=i.sender_id
JOIN channel_thread d ON d.connection_id=l.connection_id AND d.thread_id=l.thread_id
JOIN channel_activity a ON a.id=i.id
WHERE i.owner_addressed AND h.kind='group' AND h.owner_requests AND a.reply_allowed
  AND d.kind='direct' AND d.available
  AND (i.private_thread_id IS NULL OR i.private_thread_id=d.thread_id)
  AND NOT EXISTS (SELECT FROM channel_source_change s WHERE s.connection_id=i.connection_id
        AND s.thread_id=i.thread_id AND s.message_id=i.message_id);

-- Keep the origin even after revocation so a stale private turn can never become a Web turn.
CREATE VIEW channel_owner_entry AS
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
FROM channel_event i WHERE i.private_turn_id IS NOT NULL;

-- Shared by communication dispatch and connector approval/dispatch, including queued operations.
CREATE OR REPLACE FUNCTION channel_reply_memory_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT channel_reply_operations_current(turn)
      AND NOT EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=turn AND NOT u.allowed)
      AND NOT EXISTS (SELECT FROM channel_stale_read r WHERE r.turn_id=turn)
      AND NOT EXISTS (SELECT FROM conversation_message m WHERE m.turn_id=turn AND m.role='assistant'
                       AND NOT memory_background_current(m.id))
$$;
