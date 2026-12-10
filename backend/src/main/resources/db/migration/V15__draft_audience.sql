-- An owner can name a local draft audience without adding a delivery route.
CREATE TABLE memory_audience (
    id uuid PRIMARY KEY,
    owner_id text NOT NULL,
    label text NOT NULL CHECK (length(label) BETWEEN 1 AND 160),
    active boolean NOT NULL DEFAULT true,
    UNIQUE (owner_id, label)
);
