ALTER TABLE memory_job ADD COLUMN reflecting boolean NOT NULL DEFAULT false, ADD COLUMN first_failure text;
ALTER TABLE memory_revision DROP CONSTRAINT memory_collaboration_basis;
ALTER TABLE memory_revision ADD CONSTRAINT memory_collaboration_basis CHECK (
    (basis_source_id IS NULL)=(collaboration_basis IS NULL)
    AND (collaboration_basis IS NULL OR collaboration_basis IN ('note','direct','reported','observed','inferred')));
