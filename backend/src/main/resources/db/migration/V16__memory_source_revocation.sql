CREATE TABLE memory_revoked_source (
    owner_id text NOT NULL,
    source_id uuid NOT NULL,
    operation_id uuid NOT NULL,
    revoked_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id,source_id)
);

-- Keep the same logical source IDs. The eligibility filter also applies to historical data.
ALTER VIEW memory_fragment RENAME TO memory_fragment_before_revocation;
CREATE VIEW memory_fragment AS
SELECT f.* FROM memory_fragment_before_revocation f WHERE NOT EXISTS (
    SELECT FROM memory_revoked_source x WHERE x.owner_id=f.owner_id AND x.source_id=f.source_id
);
ALTER TABLE memory_evidence ADD COLUMN confirmation boolean NOT NULL DEFAULT false;
CREATE OR REPLACE VIEW memory_supported_revision AS
SELECT r.*,i.owner_id,i.current_revision FROM memory_item i JOIN memory_revision r ON i.id=r.item_id
WHERE NOT i.forgotten AND EXISTS (
    SELECT FROM memory_evidence e JOIN memory_fragment f ON f.source_id=e.source_id AND f.source_version=e.source_version
    WHERE e.item_id=r.item_id AND e.revision=r.revision AND NOT e.confirmation AND f.owner_id=i.owner_id AND strpos(f.quote,e.quote)>0
) AND NOT EXISTS (
    SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision AND e.confirmation
      AND NOT EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=i.owner_id AND f.source_id=e.source_id
                      AND f.source_version=e.source_version AND strpos(f.quote,e.quote)>0)
);
