-- Only offsets and counts are retained; the authorized source remains the authority for every retry.
ALTER TABLE memory_dream_job ADD COLUMN review_key uuid,
    ADD COLUMN next_source integer NOT NULL DEFAULT 0,
    ADD COLUMN next_offset integer NOT NULL DEFAULT 0,
    ADD COLUMN reviewed_pages integer NOT NULL DEFAULT 0,
    ADD COLUMN limited_context_pages integer NOT NULL DEFAULT 0;
