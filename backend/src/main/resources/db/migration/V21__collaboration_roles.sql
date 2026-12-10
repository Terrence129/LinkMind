CREATE TABLE memory_social_basis (
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    source_id uuid NOT NULL,
    basis text NOT NULL CHECK(basis IN ('direct','reported','inferred')),
    PRIMARY KEY(item_id,revision)
);
CREATE TABLE memory_social_participant (
    item_id uuid NOT NULL,
    revision integer NOT NULL,
    position integer NOT NULL,
    role text NOT NULL,
    mention text NOT NULL,
    actor_id uuid,
    mapping_version bigint,
    CHECK ((actor_id IS NULL)=(mapping_version IS NULL)),
    PRIMARY KEY(item_id,revision,position)
);
CREATE INDEX memory_social_participant_actor ON memory_social_participant(actor_id,item_id,revision);

CREATE FUNCTION memory_social_identity_current(item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM memory_social_participant p LEFT JOIN memory_social_actor a ON a.id=p.actor_id
        WHERE p.item_id=item AND p.revision=rev AND p.actor_id IS NOT NULL
          AND p.mapping_version IS DISTINCT FROM a.mapping_version)
$$;

CREATE FUNCTION memory_social_roles(item uuid,rev integer) RETURNS jsonb
LANGUAGE sql STABLE AS $$
    SELECT jsonb_build_object('basis',b.basis,'participants',coalesce((
        SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object('role',p.role,'mention',p.mention,
            'actorId',a.id,'personId',a.person_id,'confirmedName',a.person_name)) ORDER BY p.position)
        FROM memory_social_participant p LEFT JOIN memory_social_actor a
          ON a.id=p.actor_id AND a.mapping_version=p.mapping_version
        WHERE p.item_id=b.item_id AND p.revision=b.revision),'[]'::jsonb))
    FROM memory_social_basis b WHERE b.item_id=item AND b.revision=rev
$$;

-- A participant's own statement can be updated by that verified speaker across their linked accounts.
-- Being named in somebody else's statement does not authorize rewriting it.
CREATE FUNCTION memory_social_actor_can_update(event uuid,item uuid,rev integer) RETURNS boolean
LANGUAGE sql STABLE AS $$
    SELECT EXISTS(SELECT FROM memory_social_context next
      JOIN memory_social_basis b ON b.item_id=item AND b.revision=rev
      JOIN memory_social_context prev ON prev.source_id=b.source_id AND prev.owner_id=next.owner_id
      JOIN memory_social_actor a ON a.id=next.actor_id JOIN memory_social_actor old ON old.id=prev.actor_id
      WHERE next.source_id=event AND next.matter_id=prev.matter_id
        AND (a.id=old.id OR (a.person_id IS NOT NULL AND a.person_id=old.person_id)))
$$;

CREATE OR REPLACE VIEW memory_supported_revision AS
SELECT r.*,i.owner_id,i.current_revision FROM memory_item i JOIN memory_revision r ON i.id=r.item_id
WHERE NOT i.forgotten AND memory_social_identity_current(r.item_id,r.revision)
AND EXISTS (
    SELECT FROM memory_evidence e JOIN memory_fragment f ON f.source_id=e.source_id AND f.source_version=e.source_version
    WHERE e.item_id=r.item_id AND e.revision=r.revision AND NOT e.confirmation AND f.owner_id=i.owner_id AND strpos(f.quote,e.quote)>0
) AND NOT EXISTS (
    SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision AND e.confirmation
      AND NOT EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=i.owner_id AND f.source_id=e.source_id
                      AND f.source_version=e.source_version AND strpos(f.quote,e.quote)>0)
);
