ALTER TABLE wechat_thread
    ADD COLUMN owner_conversation_id uuid UNIQUE REFERENCES conversation(id);

CREATE TABLE wechat_owner_link (
    owner_id text PRIMARY KEY REFERENCES wechat_connection(owner_id),
    thread_id text,
    challenge_thread_id text,
    challenge text,
    expires_at timestamptz,
    FOREIGN KEY (owner_id, thread_id) REFERENCES wechat_thread(owner_id, thread_id),
    FOREIGN KEY (owner_id, challenge_thread_id) REFERENCES wechat_thread(owner_id, thread_id)
);
