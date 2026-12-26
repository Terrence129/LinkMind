-- Profile cards are public projections. Notes, drafts and favorites are private to one owner.
CREATE TABLE im_profile (
    owner uuid NOT NULL REFERENCES user_account,
    kind text NOT NULL CHECK (kind IN ('HUMAN','AGENT')),
    name text NOT NULL, bio text NOT NULL, avatar text NOT NULL,
    PRIMARY KEY(owner,kind)
);

CREATE VIEW im_person AS
SELECT u.id AS owner, u.username, u.enabled,
       jsonb_build_object('owner',u.id,'username',u.username,
           'human',jsonb_build_object('name',coalesce(h.name,u.username),'bio',coalesce(h.bio,''),'avatar',coalesce(h.avatar,'')),
           'agent',jsonb_build_object('name',coalesce(a.name,u.username || ' 的助手'),'bio',coalesce(a.bio,''),'avatar',coalesce(a.avatar,''))) AS card
FROM user_account u
LEFT JOIN im_profile h ON h.owner=u.id AND h.kind='HUMAN'
LEFT JOIN im_profile a ON a.owner=u.id AND a.kind='AGENT';

CREATE TABLE im_contact (
    owner uuid NOT NULL REFERENCES user_account,
    peer uuid NOT NULL REFERENCES user_account,
    status text NOT NULL CHECK (status IN ('NONE','INCOMING','OUTGOING','FRIEND')),
    blocked boolean NOT NULL DEFAULT false,
    note text NOT NULL DEFAULT '',
    greeting text NOT NULL DEFAULT '',
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(owner,peer),
    CHECK(owner<>peer AND (NOT blocked OR status='NONE'))
);
CREATE INDEX im_contact_peer ON im_contact(peer,owner);

CREATE TABLE im_room (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    kind text NOT NULL CHECK (kind IN ('DIRECT','GROUP')),
    direct_key text UNIQUE,
    title text NOT NULL DEFAULT '',
    announcement text NOT NULL DEFAULT '',
    invite_policy text NOT NULL DEFAULT 'ALL' CHECK (invite_policy IN ('ALL','ADMINS')),
    latest_seq bigint NOT NULL DEFAULT 0,
    membership_epoch bigint NOT NULL DEFAULT 1,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK ((kind='DIRECT')=(direct_key IS NOT NULL))
);

CREATE TABLE im_member (
    room_id uuid NOT NULL REFERENCES im_room,
    owner uuid NOT NULL REFERENCES user_account,
    role text NOT NULL CHECK (role IN ('OWNER','ADMIN','MEMBER')),
    first_seq bigint NOT NULL CHECK (first_seq>0),
    read_seq bigint NOT NULL,
    pinned boolean NOT NULL DEFAULT false,
    muted boolean NOT NULL DEFAULT false,
    draft text NOT NULL DEFAULT '',
    draft_version bigint NOT NULL DEFAULT 0,
    PRIMARY KEY(room_id,owner),
    CHECK (read_seq>=first_seq-1)
);
CREATE UNIQUE INDEX im_one_owner ON im_member(room_id) WHERE role='OWNER';
CREATE INDEX im_member_rooms ON im_member(owner,room_id);

-- One ordered stream per room. A batch forward shares one client key with numbered items.
CREATE TABLE im_message (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    room_id uuid NOT NULL REFERENCES im_room,
    seq bigint NOT NULL CHECK(seq>0),
    owner uuid NOT NULL REFERENCES user_account,
    sender_kind text NOT NULL CHECK (sender_kind IN ('HUMAN','AGENT')),
    client_id text NOT NULL,
    batch_index int NOT NULL DEFAULT 0,
    request_hash text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('TEXT','IMAGE','VIDEO','VOICE','FILE','EMOJI','LINK','LOCATION','CARD','BUNDLE','SYSTEM')),
    body jsonb NOT NULL,
    search_text text NOT NULL,
    reply_id uuid REFERENCES im_message,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    recalled_at timestamptz,
    UNIQUE(room_id,seq),
    UNIQUE(room_id,owner,sender_kind,client_id,batch_index)
);
CREATE INDEX im_timeline ON im_message(created_at DESC,id DESC) WHERE recalled_at IS NULL;
CREATE INDEX im_unread ON im_message(room_id,seq) INCLUDE(owner,sender_kind) WHERE recalled_at IS NULL AND kind<>'SYSTEM';

-- A forwarded copy has independent visibility. A quote only refers to its source.
CREATE TABLE im_message_media (
    message_id uuid NOT NULL REFERENCES im_message ON DELETE CASCADE,
    attachment_id uuid NOT NULL,
    PRIMARY KEY(message_id,attachment_id)
);
CREATE INDEX im_media_access ON im_message_media(attachment_id,message_id);

CREATE TABLE im_favorite (
    owner uuid NOT NULL REFERENCES user_account,
    message_id uuid NOT NULL REFERENCES im_message ON DELETE CASCADE,
    saved_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(owner,message_id)
);
CREATE INDEX im_saved ON im_favorite(owner,saved_at DESC,message_id DESC);
