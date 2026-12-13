-- A speaker match is evidence about this message, not a grant for older messages.
ALTER TABLE channel_event ADD COLUMN verified_owner boolean NOT NULL DEFAULT false;

CREATE OR REPLACE VIEW channel_owner_request AS
SELECT i.id, i.turn_id, i.private_turn_id, h.conversation_id AS origin, l.thread_id AS destination
FROM channel_event i
JOIN channel_thread h USING (connection_id,thread_id)
JOIN channel_owner_link l ON l.connection_id=i.connection_id AND l.subject_id=i.sender_id
JOIN channel_thread d ON d.connection_id=l.connection_id AND d.thread_id=l.thread_id
JOIN channel_activity a ON a.id=i.id
WHERE h.kind='group' AND h.owner_requests AND a.reply_allowed
  AND (i.owner_addressed OR (
      i.verified_owner AND i.trigger_kind='FOLLOW_UP' AND h.natural_replies
      AND i.reply_subscription_id IS NULL
      AND NOT EXISTS (SELECT FROM channel_source_change s WHERE s.connection_id=i.connection_id
          AND s.thread_id=i.thread_id AND s.message_id=i.reference_server_id)))
  AND d.kind='direct' AND d.available
  AND (i.private_thread_id IS NULL OR i.private_thread_id=d.thread_id)
  AND NOT EXISTS (SELECT FROM channel_source_change s WHERE s.connection_id=i.connection_id
        AND s.thread_id=i.thread_id AND s.message_id=i.message_id);
