-- The organizer checks the owner and revision at write time and reads the result
-- back before committing, as for the other memory indexes.
ALTER TABLE memory_entity_ref
    DROP CONSTRAINT memory_entity_ref_item_id_revision_fkey,
    DROP CONSTRAINT memory_entity_ref_owner_id_entity_id_fkey,
    DROP CONSTRAINT memory_entity_ref_owner_id_item_id_fkey;
