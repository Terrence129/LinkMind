-- Existing read budgets never imply consent to separate Dreaming calls.
ALTER TABLE social_exploration ADD COLUMN learn_snapshots boolean NOT NULL DEFAULT false;
