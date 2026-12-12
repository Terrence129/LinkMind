-- One private Web profile per owner. It is independent of channel identities and grants.
CREATE TABLE assistant_preferences (
    owner_id text PRIMARY KEY,
    revision bigint NOT NULL CHECK (revision > 0),
    display_name text NOT NULL CHECK (length(display_name) <= 32),
    avatar text NOT NULL CHECK (length(avatar) <= 65536),
    style text NOT NULL CHECK (length(style) <= 500),
    instructions text NOT NULL CHECK (length(instructions) <= 2000),
    introduced boolean NOT NULL
);
