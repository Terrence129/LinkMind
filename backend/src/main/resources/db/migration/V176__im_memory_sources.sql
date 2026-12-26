-- Keep all existing channel and memory reset restrictions. Only an explicit per-message
-- selection creates a native feed. Recheck membership and the original on every Memory read.
CREATE INDEX im_selected_evidence ON memory_social_feed(matter_id,channel_key,owner_id)
    WHERE active AND application='native';

CREATE VIEW im_selected_message AS
SELECT f.id,f.owner_id,f.application,f.account_key,f.channel_key,f.matter_id,f.matter_label,
       m.id AS message_id,m.created_at
FROM memory_social_feed f
JOIN im_message m ON m.id=CASE WHEN f.application='native' THEN f.channel_key::uuid END AND m.room_id=f.matter_id
JOIN im_member p ON p.room_id=m.room_id AND p.owner=CASE WHEN f.application='native' THEN f.owner_id::uuid END
WHERE f.active AND f.application='native' AND f.account_key=f.owner_id AND m.seq>=p.first_seq
  AND m.recalled_at IS NULL AND m.kind='TEXT' AND m.sender_kind='HUMAN'
  AND m.body->>'forwarded'='false';

DO $$
BEGIN
    EXECUTE format('CREATE OR REPLACE VIEW channel_memory_scope AS
        SELECT * FROM (%s) existing
        UNION ALL
        SELECT owner_id,id,1::bigint,application,account_key,channel_key,matter_id,matter_label,
               created_at,created_at FROM im_selected_message',
        rtrim(pg_get_viewdef('channel_memory_scope'::regclass,true), E'; \n'));
END $$;

-- Invalidate active model snapshots in the same commit. No background analysis or new jobs.
CREATE FUNCTION im_withdraw_evidence() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE room uuid; message text; principal text;
BEGIN
    IF TG_TABLE_NAME='im_member' THEN
        room := OLD.room_id;
        principal := OLD.owner::text;
    ELSE
        room := NEW.room_id;
        message := NEW.id::text;
    END IF;
    WITH withdrawn AS (
        UPDATE memory_social_feed SET active=false
        WHERE application='native' AND matter_id=room AND active
          AND (message IS NULL OR channel_key=message)
          AND (principal IS NULL OR owner_id=principal)
        RETURNING owner_id
    )
    UPDATE memory_owner o SET version=o.version+1 WHERE o.owner_id IN (SELECT owner_id FROM withdrawn);
    RETURN NULL;
END $$;
CREATE TRIGGER im_evidence_recalled AFTER UPDATE OF recalled_at ON im_message FOR EACH ROW
    WHEN (NEW.recalled_at IS NOT NULL) EXECUTE FUNCTION im_withdraw_evidence();
CREATE TRIGGER im_evidence_left AFTER DELETE ON im_member FOR EACH ROW
    EXECUTE FUNCTION im_withdraw_evidence();
