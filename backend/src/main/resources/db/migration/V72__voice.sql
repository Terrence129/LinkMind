-- A missing field inherits its parent. Voices carry no authority to post to a channel.
CREATE TABLE voice_preference (
    owner_id text NOT NULL, scope text NOT NULL, voice text,
    mode text CHECK (mode IN ('TEXT','MATCH','VOICE','BOTH','AUTO')),
    enabled boolean NOT NULL DEFAULT false,
    PRIMARY KEY(owner_id,scope)
);
CREATE TABLE voice_profile (
    id uuid PRIMARY KEY, owner_id text NOT NULL, name text NOT NULL, workspace text NOT NULL,
    remote_id text, status text NOT NULL, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX voice_owner ON voice_profile(owner_id);
-- Only submitted notes and generated replies are kept with messages. Dictation is transient.
CREATE TABLE voice_clip (
    id uuid PRIMARY KEY, owner_id text NOT NULL, conversation_id uuid NOT NULL REFERENCES conversation ON DELETE CASCADE,
    message_id uuid UNIQUE REFERENCES conversation_message ON DELETE CASCADE,
    transcript text NOT NULL, audio bytea NOT NULL, voice text, created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX voice_clip_conversation ON voice_clip(conversation_id);
-- The arrival cursor can advance before a media download finishes. No placeholder user turn.
CREATE TABLE channel_audio (
    connection_id uuid NOT NULL REFERENCES channel_connection ON DELETE CASCADE,
    thread_id text NOT NULL, message_id text NOT NULL, sender_id text NOT NULL, server_id text NOT NULL,
    grant_version bigint NOT NULL, cursor bigint NOT NULL, trigger_kind text NOT NULL, watches text NOT NULL, spoken boolean NOT NULL,
    state text NOT NULL DEFAULT 'WAITING', attempts integer NOT NULL DEFAULT 0,
    retry_at timestamptz NOT NULL DEFAULT now(), digest text, transcript text,
    event_id uuid UNIQUE REFERENCES channel_event ON DELETE CASCADE,
    PRIMARY KEY(connection_id,thread_id,message_id)
);
CREATE INDEX channel_audio_pending ON channel_audio(connection_id,retry_at) WHERE state='WAITING';
-- One immutable plan per original operation. Receipts belong to its parts, including partial results.
CREATE TABLE channel_voice_part (
    operation_id uuid NOT NULL, part integer NOT NULL, connection_id uuid NOT NULL REFERENCES channel_connection,
    thread_id text NOT NULL, voice text NOT NULL, mode text NOT NULL, content_hash text NOT NULL,
    source_id text, audio_hash text, body text NOT NULL, state text NOT NULL DEFAULT 'READY',
    job_id text, started_at timestamptz, evidence jsonb, PRIMARY KEY(operation_id,part)
);
