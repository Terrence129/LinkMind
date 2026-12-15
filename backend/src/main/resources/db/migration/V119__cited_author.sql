-- References to the author of a specific live fact expire with that fact.
-- No synthetic alias for an entire account. A conflicting self-introduction cannot rebind it.
CREATE OR REPLACE VIEW memory_profile_speaker AS
SELECT t.owner_id,t.item_id,t.revision,s.actor_id,s.source_name,
       ref.subject
FROM memory_topic_member t JOIN memory_revision b USING(item_id,revision)
JOIN memory_social_context s ON s.source_id=b.basis_source_id AND s.owner_id=t.owner_id
JOIN memory_social_event e ON e.id=s.source_id
CROSS JOIN LATERAL (VALUES (t.speaker_entity_id),(md5('author/'||t.item_id||'/'||t.revision)::uuid)) ref(subject)
WHERE ref.subject IS NOT NULL AND NOT s.owner_speaker AND NOT s.assistant_speaker AND s.origin_id IS NULL
  AND e.channel_input->>'observation' IS NULL
  AND EXISTS (
    SELECT FROM memory_evidence p WHERE p.item_id=t.item_id AND p.revision=t.revision
      AND NOT p.confirmation AND p.source_id=s.source_id AND p.source_version=s.source_version
      AND memory_origin_passage_visible(t.owner_id,p.source_id,p.source_version,p.quote)
  );
