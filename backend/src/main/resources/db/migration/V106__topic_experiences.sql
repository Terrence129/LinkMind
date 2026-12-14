-- Derived navigation. Never used to grant access or as a substitute for a cited statement.
ALTER TABLE memory_topic_member
    ADD COLUMN experience text CHECK (length(experience) BETWEEN 1 AND 400),
    ADD COLUMN related jsonb NOT NULL DEFAULT '[]' CHECK (jsonb_typeof(related)='array');
