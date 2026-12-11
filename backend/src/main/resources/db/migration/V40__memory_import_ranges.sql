-- One analysis task per original source range. A split parent stays in the history
-- while only its leaf ranges count toward import coverage.
CREATE TABLE memory_import_range (
    turn_id uuid NOT NULL,
    start_offset integer NOT NULL,
    end_offset integer NOT NULL,
    source_version text NOT NULL,
    state text NOT NULL CHECK (state IN ('PENDING','DONE','FAILED','SPLIT')),
    failures integer NOT NULL DEFAULT 0,
    reason text,
    PRIMARY KEY (turn_id,start_offset,end_offset),
    CHECK (start_offset>=0 AND end_offset>start_offset)
);
