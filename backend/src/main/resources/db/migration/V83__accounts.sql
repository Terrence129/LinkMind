-- A username is a login handle. Only the server-generated UUID owns business data.
CREATE TABLE user_account (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    username text NOT NULL CHECK (username ~ '^[A-Za-z0-9_-]{3,32}$' AND lower(username) <> 'local'),
    role text NOT NULL DEFAULT 'USER' CHECK (role IN ('ADMIN', 'USER')),
    enabled boolean NOT NULL DEFAULT true,
    password_hash text NOT NULL,
    recovery_hash text,
    session_version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((lower(username) = 'admin') = (role = 'ADMIN'))
);
CREATE UNIQUE INDEX user_account_login ON user_account (lower(username));
