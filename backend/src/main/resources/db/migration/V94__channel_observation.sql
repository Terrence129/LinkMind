-- Prior "observe_all" consent is only for subscribed work. Ordinary messages
-- and unpaired direct messages need prospective, per-conversation consent.
ALTER TABLE channel_resource ADD COLUMN observe_memory_since timestamptz;
CREATE OR REPLACE VIEW channel_thread AS
    SELECT h.* FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id;
ALTER TABLE channel_connection ADD COLUMN record_memory_since timestamptz NOT NULL DEFAULT '-infinity';
CREATE OR REPLACE VIEW channel_route AS SELECT * FROM channel_connection WHERE selected;

-- Check the same boundary on admission and on every read. Group reception can
-- use the account grant. An unpaired direct chat always requires its own grant.
CREATE VIEW channel_memory_scope AS
    SELECT h.owner_id,h.connection_id,c.version,c.application,c.account_id,h.thread_id,h.conversation_id,
           CASE WHEN h.kind='group' THEN h.title ELSE '私聊' END AS title,
           CASE WHEN h.kind='group' THEN c.record_memory_since END AS reception_since,
           CASE WHEN h.kind='group' AND h.observe_memory_since IS NOT NULL
                THEN greatest(c.record_memory_since,h.observe_memory_since) ELSE h.observe_memory_since END AS observed_since
    FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id
    WHERE c.enabled AND h.available AND (
        (h.kind='group' AND c.record_memory) OR
        (h.kind='direct' AND h.observe_memory_since IS NOT NULL AND NOT EXISTS (
            SELECT FROM channel_owner_link l WHERE l.connection_id=c.id AND l.thread_id=h.thread_id)));

-- A channel event is its own source. Freeze the processing route at admission,
-- even when the group has never had a model turn. Legacy feeds keep their turn.
ALTER TABLE memory_social_feed ALTER COLUMN model_turn DROP NOT NULL;
ALTER TABLE memory_social_event ADD COLUMN channel_input jsonb;
UPDATE memory_social_event e SET channel_input=jsonb_build_object(
    'ordinary',false,'owner',w.verified_owner,'assistant',false)
FROM memory_social_feed f JOIN channel_resource h ON h.conversation_id=f.matter_id AND h.owner_id=f.owner_id
JOIN channel_connection c ON c.id=h.connection_id AND c.application=f.application AND c.account_id=f.account_key
JOIN channel_event w ON w.connection_id=h.connection_id AND w.thread_id=h.thread_id
WHERE e.feed_id=f.id AND e.external_message=w.message_id AND h.kind='group' AND h.thread_id=f.channel_key;
INSERT INTO memory_source_exclusion(owner_id,source_id,scope,operation_id,revoked_at)
SELECT f.owner_id,e.id,'SOURCE',gen_random_uuid(),now()
FROM memory_social_event e JOIN memory_social_feed f ON f.id=e.feed_id
JOIN channel_resource h ON h.conversation_id=f.matter_id
JOIN channel_source_change x ON x.connection_id=h.connection_id AND x.thread_id=h.thread_id AND x.message_id=e.external_message
WHERE e.channel_input IS NOT NULL ON CONFLICT DO NOTHING;
CREATE INDEX memory_social_server ON memory_social_event(feed_id,(channel_input->>'server'))
    WHERE channel_input IS NOT NULL;
CREATE OR REPLACE VIEW memory_social_context AS
    SELECT f.owner_id,e.id AS source_id,e.id AS turn_id,e.occurred_at,e.body,
           md5(jsonb_build_array(e.body,a.mapping_version,e.origin_id)::text) AS source_version,
           f.matter_id,f.matter_label,f.application,a.id AS actor_id,
           coalesce(e.channel_input->>'name',a.source_name) AS source_name,
           a.person_id,a.person_name,e.origin_id,coalesce(e.origin_id,e.id) AS original_basis,
           coalesce((e.channel_input->>'owner')::boolean,false) AS owner_speaker,
           coalesce((e.channel_input->>'assistant')::boolean,false) AS assistant_speaker
    FROM memory_social_event e JOIN memory_social_feed f ON f.id=e.feed_id AND f.active
    JOIN memory_social_actor a ON a.id=e.actor_id AND a.owner_id=f.owner_id
    WHERE e.channel_input IS NULL OR EXISTS (
        SELECT FROM channel_memory_scope h
        WHERE h.conversation_id=f.matter_id AND h.thread_id=f.channel_key
          AND h.owner_id=f.owner_id AND h.application=f.application AND h.account_id=f.account_key
          AND e.occurred_at>=CASE WHEN (e.channel_input->>'ordinary')::boolean THEN h.observed_since ELSE h.reception_since END
    );

-- An explicitly mentioned member can be known before speaking. Keep the
-- mention bound to the visible passage, with no extra source or authority.
CREATE VIEW memory_social_presence AS
SELECT s.owner_id,s.source_id,s.matter_id,s.matter_label,s.occurred_at,s.application,
       p.actor_id,p.source_name,p.mentioned,s.owner_speaker AND NOT p.mentioned AS owner_speaker,
       s.assistant_speaker AND NOT p.mentioned AS assistant_speaker
FROM memory_social_context s JOIN memory_social_event e ON e.id=s.source_id
JOIN memory_social_feed f ON f.id=e.feed_id
CROSS JOIN LATERAL (
    SELECT s.actor_id,s.source_name,false AS mentioned
    UNION ALL
    SELECT a.id,m.value,true FROM jsonb_each_text(e.channel_input->'mentions') m
    JOIN memory_social_actor a ON a.owner_id=s.owner_id AND a.application=s.application
        AND a.account_key=f.account_key AND a.speaker_key=m.key
) p
WHERE EXISTS (SELECT FROM memory_search_fragment v WHERE v.owner_id=s.owner_id AND v.source_id=s.source_id
              AND (NOT p.mentioned OR strpos(v.quote,'@'||p.source_name)>0));
