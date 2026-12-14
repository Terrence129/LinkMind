-- A private owner instruction may narrow contact or supply facts for one actual audience.
-- Keep the instruction private. Bind pending replies to the revision they actually saw.
ALTER TABLE channel_resource ADD COLUMN reception jsonb;
ALTER TABLE channel_event ADD COLUMN reception_id uuid;

-- Only a whole field from a live owner-authored fact can be selected. A summary is never a field.
CREATE VIEW channel_reception_field AS
SELECT r.owner_id,r.item_id,r.revision,f.value
FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
JOIN memory_item i ON i.id=r.item_id AND i.matter_id IS NULL
CROSS JOIN LATERAL jsonb_each_text(r.fields) f
WHERE r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
  AND EXISTS (SELECT FROM memory_evidence e JOIN memory_user_source u
      ON u.source_id=e.source_id AND u.source_version=e.source_version AND u.owner_id=r.owner_id
      WHERE e.item_id=r.item_id AND e.revision=r.revision AND NOT e.confirmation AND strpos(e.quote,f.value)>0);

CREATE VIEW channel_current_reception AS
SELECT h.connection_id,h.thread_id,(r->>'operation')::uuid AS operation,r->'share' AS share
FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id AND c.owner_id=h.owner_id
CROSS JOIN LATERAL (SELECT h.reception AS r) v
JOIN memory_reference_source s ON s.source_id=(r->>'source')::uuid AND s.owner_id=h.owner_id
WHERE r IS NOT NULL AND h.available AND c.enabled AND c.receive_replies
  AND c.account_id=r->>'accountId'
  AND (r->'share'='[]'::jsonb OR
       (c.version=(r->>'accountVersion')::bigint AND h.guidance_revision=(r->>'revision')::bigint))
  AND s.source_version=r->>'version'
  AND NOT EXISTS (SELECT FROM jsonb_to_recordset(r->'prior') p(item_id uuid,revision int,value text)
      WHERE NOT EXISTS (SELECT FROM channel_reception_field f WHERE f.owner_id=h.owner_id
          AND f.item_id=p.item_id AND f.revision=p.revision AND f.value=p.value))
  AND NOT EXISTS (SELECT FROM memory_source_exclusion x WHERE x.owner_id=s.owner_id AND x.source_id=s.source_id);

CREATE FUNCTION channel_limited_contact(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT EXISTS(SELECT FROM channel_event e JOIN channel_current_reception r
        ON r.connection_id=e.connection_id AND r.thread_id=e.thread_id
        WHERE e.turn_id=turn AND NOT e.owner_turn AND r.share='[]'::jsonb)
$$;

CREATE OR REPLACE FUNCTION channel_reply_memory_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT channel_reply_operations_current(turn)
      AND NOT EXISTS (SELECT FROM channel_event e WHERE e.turn_id=turn AND e.reception_id IS NOT NULL
            AND NOT EXISTS (SELECT FROM channel_current_reception r WHERE r.connection_id=e.connection_id
              AND r.thread_id=e.thread_id AND r.operation=e.reception_id))
      AND NOT EXISTS (SELECT FROM channel_owner_entry u WHERE u.turn_id=turn AND NOT u.allowed)
      AND NOT EXISTS (SELECT FROM stale_delivery_preference p WHERE p.turn_id=turn)
      AND NOT EXISTS (SELECT FROM channel_stale_read r WHERE r.turn_id=turn)
      AND NOT EXISTS (SELECT FROM conversation_turn t JOIN channel_history_invalid h ON h.worker_id=t.conversation_id
                      WHERE t.id=turn)
      AND NOT EXISTS (SELECT FROM conversation_message m WHERE m.turn_id=turn AND m.role='assistant'
                       AND NOT memory_background_current(m.id))
$$;
