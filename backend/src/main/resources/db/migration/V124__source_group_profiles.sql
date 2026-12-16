-- One optional, trusted conversation reference per profile. A title is never a key.
ALTER TABLE memory_entity ADD COLUMN conversation_id uuid;
CREATE UNIQUE INDEX memory_group_identity ON memory_entity(owner_id,conversation_id)
    WHERE conversation_id IS NOT NULL;

-- Only primary, directly observed messages from a currently authorized group.
-- memory_social_context checks the feed's owner, platform, account, thread and grant.
CREATE VIEW memory_group_source AS
SELECT s.owner_id,b.item_id,b.revision,s.matter_id AS conversation_id,s.matter_label AS label,
       h.title,h.kind,coalesce(p.entity_id,md5(s.owner_id||'/conversation/'||s.matter_id)::uuid) AS entity_id
FROM memory_revision b JOIN memory_social_context s ON s.source_id=b.basis_source_id
JOIN memory_social_event e ON e.id=s.source_id
JOIN channel_resource h ON h.owner_id=s.owner_id AND h.conversation_id=s.matter_id AND h.kind='group'
LEFT JOIN memory_entity p ON p.owner_id=s.owner_id AND p.conversation_id=s.matter_id
WHERE e.channel_input IS NOT NULL AND e.channel_input->>'observation' IS NULL AND s.origin_id IS NULL
  AND EXISTS (SELECT FROM memory_evidence c WHERE c.item_id=b.item_id AND c.revision=b.revision
      AND NOT c.confirmation AND c.source_id=s.source_id AND c.source_version=s.source_version
      AND memory_origin_passage_visible(s.owner_id,c.source_id,c.source_version,c.quote));

-- Recover only unambiguous full-title mentions in the source group. Never move a
-- sibling just because it has the same old entity_id, or collapse a repeated namesake.
CREATE TEMP TABLE source_mentions ON COMMIT DROP AS
SELECT x.owner_id,x.item_id,x.revision,x.mention,x.entity_id,g.conversation_id,r.created_at
FROM memory_entity_ref x JOIN memory_group_source g USING(owner_id,item_id,revision)
JOIN memory_revision r USING(item_id,revision)
WHERE x.mention>0 AND g.kind=ANY(x.kinds)
  AND translate(lower(x.label),E' \t\r\n　','') IN
      (translate(lower(g.label),E' \t\r\n　',''),translate(lower(g.title),E' \t\r\n　',''))
  AND strpos(r.statement,x.label)=x.mention
  AND strpos(substr(r.statement,x.mention+length(x.label)),x.label)=0;

-- Keep an existing ID only if every reference belongs to this group.
WITH reusable AS (
    SELECT m.owner_id,m.conversation_id,m.entity_id,min(m.created_at) AS first_seen
    FROM source_mentions m
    GROUP BY m.owner_id,m.conversation_id,m.entity_id
    HAVING count(*)=(SELECT count(*) FROM memory_entity_ref x
                     WHERE x.owner_id=m.owner_id AND x.entity_id=m.entity_id)
       AND NOT EXISTS (SELECT FROM memory_topic_member t
                       WHERE t.owner_id=m.owner_id AND t.speaker_entity_id=m.entity_id)
), chosen AS (
    SELECT DISTINCT ON (owner_id,conversation_id) owner_id,conversation_id,entity_id
    FROM reusable ORDER BY owner_id,conversation_id,first_seen,entity_id
)
UPDATE memory_entity e SET conversation_id=c.conversation_id
FROM chosen c WHERE e.owner_id=c.owner_id AND e.entity_id=c.entity_id;

INSERT INTO memory_entity(owner_id,entity_id,conversation_id)
SELECT DISTINCT owner_id,md5(owner_id||'/conversation/'||conversation_id)::uuid,conversation_id
FROM source_mentions ON CONFLICT DO NOTHING;

UPDATE memory_entity_ref x SET entity_id=e.entity_id
FROM source_mentions m JOIN memory_entity e USING(owner_id,conversation_id)
WHERE x.owner_id=m.owner_id AND x.item_id=m.item_id AND x.revision=m.revision
  AND x.mention=m.mention AND x.entity_id<>e.entity_id;
