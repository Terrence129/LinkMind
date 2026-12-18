-- How the owner talks (prominence 3). Learned like any note, supplied apart from background.
-- Approval binds to one revision, so a rewritten note needs a new approval before others see it.
ALTER TABLE memory_topic_member DROP CONSTRAINT memory_topic_member_prominence_check,
    ADD CONSTRAINT memory_topic_member_prominence_check CHECK (prominence BETWEEN 0 AND 3),
    ADD COLUMN voice_approved_at timestamptz;

CREATE OR REPLACE VIEW memory_current_background AS
SELECT t.owner_id,t.item_id,t.revision,r.statement,r.created_at,t.prominence
FROM memory_topic_member t JOIN memory_supported_revision r USING(owner_id,item_id,revision)
JOIN memory_applicability a USING(item_id,revision)
WHERE t.prominence IN (1,2) AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
  AND (t.prominence=2 OR r.created_at>now()-interval '30 days')
  AND NOT EXISTS (SELECT FROM memory_evidence e WHERE e.item_id=t.item_id AND e.revision=t.revision
                   AND e.subject_scope='other' AND NOT e.confirmation);

-- Every piece of evidence must be the owner's own words: a private message, or a channel
-- message the channel verified as the owner's. The model's label alone is not enough.
CREATE VIEW memory_current_voice AS
SELECT t.owner_id,t.item_id,t.revision,r.statement,r.created_at,t.voice_approved_at
FROM memory_topic_member t JOIN memory_supported_revision r USING(owner_id,item_id,revision)
JOIN memory_applicability a USING(item_id,revision)
WHERE t.prominence=3 AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
  AND EXISTS (SELECT FROM memory_evidence e WHERE e.item_id=t.item_id AND e.revision=t.revision AND NOT e.confirmation)
  AND NOT EXISTS (
      SELECT FROM memory_evidence e WHERE e.item_id=t.item_id AND e.revision=t.revision AND NOT e.confirmation
        AND (e.subject_scope='other'
             OR NOT EXISTS (SELECT FROM memory_user_source u WHERE u.owner_id=t.owner_id AND u.source_id=e.source_id)
                AND NOT EXISTS (SELECT FROM memory_social_context s WHERE s.owner_id=t.owner_id AND s.source_id=e.source_id
                                AND s.owner_speaker AND NOT s.assistant_speaker)));
