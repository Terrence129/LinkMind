-- A new selection is a new right to use that one message. Keep the source
-- identity for forgetting and preserve all unrelated, still valid receipts.
ALTER TABLE memory_social_feed ADD COLUMN selection_revision bigint NOT NULL DEFAULT 0;

CREATE FUNCTION im_renew_selection() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.selection_revision := OLD.selection_revision+1;
    UPDATE memory_owner SET version=version+1 WHERE owner_id=NEW.owner_id;
    RETURN NEW;
END $$;
CREATE TRIGGER im_reselect BEFORE UPDATE OF active ON memory_social_feed FOR EACH ROW
    WHEN (OLD.application='native' AND NOT OLD.active AND NEW.active)
    EXECUTE FUNCTION im_renew_selection();

CREATE OR REPLACE VIEW memory_social_context AS
    SELECT f.owner_id,e.id AS source_id,e.id AS turn_id,e.occurred_at,e.body,
           CASE WHEN f.selection_revision=0 THEN md5(jsonb_build_array(e.body,a.mapping_version,e.origin_id)::text)
                ELSE md5(jsonb_build_array(e.body,a.mapping_version,e.origin_id,f.selection_revision)::text)
           END AS source_version,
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
