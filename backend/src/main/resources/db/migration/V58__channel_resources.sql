-- Move existing rows in place. No new privileges, event replay or outbox re-keying.
DROP VIEW assistant_activity_record;
DROP VIEW wechat_work_activity;
ALTER TABLE conversation DROP CONSTRAINT conversation_entry_check;
ALTER TABLE conversation_turn DROP CONSTRAINT conversation_turn_entry_check;
UPDATE conversation SET entry='EXTERNAL' WHERE entry='WECHAT';
UPDATE conversation_turn SET entry='EXTERNAL' WHERE entry='WECHAT';
ALTER TABLE conversation ADD CHECK(entry IN ('CHAT','MAIN','WORKER','EXTERNAL'));
ALTER TABLE conversation_turn ADD CHECK(entry IN ('CHAT','MAIN','WORKER','EXTERNAL'));

ALTER TABLE wechat_connection RENAME TO channel_connection;
ALTER TABLE wechat_thread RENAME TO channel_resource;
ALTER TABLE wechat_inbox RENAME TO channel_event;
ALTER TABLE wechat_owner_link RENAME TO channel_owner_link;
ALTER TABLE wechat_work_notice RENAME TO channel_work_notice;
ALTER TABLE delegated_work_wechat_source RENAME TO channel_subscription;

-- The transport bound to the local bridge is selected explicitly. Other accounts
-- retain independent identities, histories and grants even when not selected.
ALTER TABLE channel_connection
    ADD COLUMN id uuid NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN application text,
    ADD COLUMN label text,
    ADD COLUMN selected boolean NOT NULL DEFAULT false,
    ADD COLUMN can_initiate boolean NOT NULL DEFAULT false,
    ADD COLUMN archive_read boolean NOT NULL DEFAULT false,
    ADD COLUMN receive_replies boolean NOT NULL DEFAULT false,
    ADD COLUMN direct_send boolean NOT NULL DEFAULT false,
    ADD COLUMN record_memory boolean NOT NULL DEFAULT false;
UPDATE channel_connection SET application='wechat',label='微信',selected=true,
    can_initiate=true, receive_replies=true, record_memory=true;
ALTER TABLE channel_connection ALTER COLUMN application SET NOT NULL, ALTER COLUMN label SET NOT NULL;
ALTER TABLE channel_resource DROP CONSTRAINT wechat_thread_owner_id_fkey, DROP CONSTRAINT wechat_thread_kind_check;
ALTER TABLE channel_owner_link DROP CONSTRAINT wechat_owner_link_owner_id_fkey;
ALTER TABLE conversation_notice DROP CONSTRAINT conversation_notice_owner_id_fkey;
ALTER TABLE channel_connection DROP CONSTRAINT wechat_connection_pkey, DROP CONSTRAINT wechat_connection_account_id_key,
    ADD PRIMARY KEY(id), ADD UNIQUE(application,account_id), ADD UNIQUE(owner_id,id);
CREATE UNIQUE INDEX channel_selected_route ON channel_connection(owner_id) WHERE selected;
CREATE VIEW channel_route AS SELECT * FROM channel_connection WHERE selected;

ALTER TABLE channel_owner_link DROP CONSTRAINT wechat_owner_link_owner_id_thread_id_fkey,
    DROP CONSTRAINT wechat_owner_link_owner_id_challenge_thread_id_fkey, DROP CONSTRAINT wechat_owner_link_pkey;
ALTER TABLE channel_event DROP CONSTRAINT wechat_inbox_owner_id_thread_id_fkey,
    DROP CONSTRAINT wechat_inbox_owner_id_message_id_key, ALTER COLUMN turn_id DROP NOT NULL;
ALTER TABLE channel_work_notice DROP CONSTRAINT wechat_work_notice_owner_id_thread_id_fkey;
ALTER TABLE channel_resource DROP CONSTRAINT wechat_thread_pkey;

ALTER TABLE channel_resource ADD COLUMN connection_id uuid;
UPDATE channel_resource r SET connection_id=c.id FROM channel_connection c WHERE r.owner_id=c.owner_id;
ALTER TABLE channel_resource ALTER COLUMN connection_id SET NOT NULL,
    ADD FOREIGN KEY(owner_id,connection_id) REFERENCES channel_connection(owner_id,id);
ALTER TABLE channel_owner_link ADD COLUMN connection_id uuid;
UPDATE channel_owner_link r SET connection_id=c.id FROM channel_connection c WHERE r.owner_id=c.owner_id;
ALTER TABLE channel_owner_link ALTER COLUMN connection_id SET NOT NULL,
    ADD FOREIGN KEY(owner_id,connection_id) REFERENCES channel_connection(owner_id,id);
ALTER TABLE channel_event ADD COLUMN connection_id uuid;
UPDATE channel_event r SET connection_id=c.id FROM channel_connection c WHERE r.owner_id=c.owner_id;
ALTER TABLE channel_event ALTER COLUMN connection_id SET NOT NULL,
    ADD FOREIGN KEY(owner_id,connection_id) REFERENCES channel_connection(owner_id,id);
ALTER TABLE channel_work_notice ADD COLUMN connection_id uuid;
UPDATE channel_work_notice r SET connection_id=c.id FROM channel_connection c WHERE r.owner_id=c.owner_id;
ALTER TABLE channel_work_notice ALTER COLUMN connection_id SET NOT NULL,
    ADD FOREIGN KEY(owner_id,connection_id) REFERENCES channel_connection(owner_id,id);
ALTER TABLE conversation_notice ADD COLUMN connection_id uuid;
UPDATE conversation_notice r SET connection_id=c.id FROM channel_connection c WHERE r.owner_id=c.owner_id;
ALTER TABLE conversation_notice ALTER COLUMN connection_id SET NOT NULL,
    ADD FOREIGN KEY(owner_id,connection_id) REFERENCES channel_connection(owner_id,id);

ALTER TABLE channel_resource ADD PRIMARY KEY(connection_id,thread_id),
    ADD UNIQUE(connection_id,conversation_id),
    ADD COLUMN history_allowed boolean NOT NULL DEFAULT false,
    ADD COLUMN observe_all boolean NOT NULL DEFAULT false;
ALTER TABLE channel_owner_link ADD PRIMARY KEY(connection_id),
    ADD FOREIGN KEY(connection_id,thread_id) REFERENCES channel_resource(connection_id,thread_id),
    ADD FOREIGN KEY(connection_id,challenge_thread_id) REFERENCES channel_resource(connection_id,thread_id);
ALTER TABLE channel_event ADD UNIQUE(connection_id,thread_id,message_id),
    ADD FOREIGN KEY(connection_id,thread_id) REFERENCES channel_resource(connection_id,thread_id);
ALTER TABLE channel_work_notice ADD FOREIGN KEY(connection_id,thread_id) REFERENCES channel_resource(connection_id,thread_id);
ALTER TABLE conversation_notice ADD FOREIGN KEY(connection_id,target) REFERENCES channel_resource(connection_id,conversation_id),
    ADD COLUMN composition jsonb NOT NULL DEFAULT '{}'::jsonb,
    ADD COLUMN dispatch_payload jsonb,
    ADD COLUMN failure_reason text;
CREATE INDEX channel_resource_conversation ON channel_resource(owner_id,conversation_id);
CREATE VIEW channel_thread AS SELECT h.* FROM channel_resource h JOIN channel_route c ON c.id=h.connection_id;

-- Keep a single reply authority, with independent deliveries to any number of watchers.
ALTER TABLE channel_subscription DROP CONSTRAINT delegated_work_wechat_source_conversation_id_key,
    ADD UNIQUE(work_id,conversation_id);
CREATE INDEX channel_subscription_resource ON channel_subscription(conversation_id);
CREATE TABLE channel_delivery (
    event_id uuid NOT NULL REFERENCES channel_event(id),
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    subscription_id uuid NOT NULL,
    PRIMARY KEY(event_id,work_id)
);
INSERT INTO channel_delivery SELECT id,work_id,watch_id FROM channel_event WHERE work_id IS NOT NULL;
ALTER TABLE channel_event RENAME COLUMN work_id TO reply_work_id;
ALTER TABLE channel_event RENAME COLUMN watch_id TO reply_subscription_id;
UPDATE delegated_work_input SET source='channel' WHERE source='wechat';

-- Tool results must still belong to the same grant on the next model call.
CREATE TABLE channel_read (
    operation_id uuid PRIMARY KEY,
    turn_id uuid NOT NULL REFERENCES conversation_turn(id),
    connection_id uuid NOT NULL REFERENCES channel_connection(id),
    grant_version bigint NOT NULL,
    resource_id uuid REFERENCES channel_resource(conversation_id),
    subscription_id uuid,
    invalidated boolean NOT NULL DEFAULT false
);
CREATE INDEX channel_read_turn ON channel_read(turn_id);
CREATE TABLE channel_read_source (
    operation_id uuid NOT NULL REFERENCES channel_read(operation_id),
    thread_id text NOT NULL,
    message_id text NOT NULL,
    PRIMARY KEY(operation_id,thread_id,message_id)
);
CREATE INDEX channel_read_original ON channel_read_source(thread_id,message_id);
CREATE VIEW channel_stale_read AS
SELECT r.operation_id,r.turn_id FROM channel_read r JOIN channel_connection c ON c.id=r.connection_id
WHERE r.invalidated OR NOT c.enabled OR NOT c.selected OR c.version<>r.grant_version
   OR (r.subscription_id IS NOT NULL AND NOT EXISTS(SELECT FROM channel_subscription s WHERE s.id=r.subscription_id));

-- Separate conversation, archive and adapter identifiers. Preserve social feed IDs and grants.
UPDATE memory_social_feed f SET application=c.application FROM channel_connection c
WHERE c.owner_id=f.owner_id AND f.application='agent-wechat' AND c.account_id=f.account_key
    AND EXISTS (SELECT FROM channel_resource r WHERE r.connection_id=c.id AND r.conversation_id=f.matter_id);
DROP FUNCTION wechat_reply_memory_current(uuid);
DROP FUNCTION wechat_reply_operations_current(uuid);
DROP FUNCTION wechat_group_memory_current(uuid);
DROP FUNCTION wechat_group_memory_feed(uuid);
CREATE FUNCTION channel_group_memory_feed(turn uuid) RETURNS uuid LANGUAGE sql STABLE AS $$
    SELECT f.id FROM channel_event w
    JOIN channel_resource h USING (owner_id, connection_id, thread_id)
    JOIN channel_connection c ON c.id=w.connection_id
    JOIN memory_social_feed f ON f.owner_id=w.owner_id AND f.application=c.application
        AND f.account_key=c.account_id AND f.channel_key=w.thread_id AND f.active
    WHERE w.turn_id=turn AND h.kind='group' AND h.conversation_id=f.matter_id
$$;

-- Recheck the exact fields used by a group turn before reuse or dispatch.
CREATE FUNCTION channel_group_memory_current(operation uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM conversation_tool_call op
        JOIN conversation_turn t ON t.id=op.turn_id AND t.entry='EXTERNAL'
        CROSS JOIN LATERAL jsonb_array_elements(op.receipt->'revisions') field
        WHERE op.operation_id=operation AND op.tool IN ('memory_search','memory_get')
          AND NOT EXISTS (
            SELECT FROM memory_grant g
            JOIN memory_supported_revision r ON r.owner_id=g.owner_id AND r.item_id=g.item_id
            JOIN memory_applicability a ON a.item_id=r.item_id AND a.revision=r.revision
            WHERE g.audience_id=channel_group_memory_feed(t.id) AND g.purpose='group_reply' AND NOT g.revoked
              AND (g.expires_at IS NULL OR g.expires_at>now())
              AND r.item_id=(field->>'itemId')::uuid AND r.revision=(field->>'revision')::integer
              AND r.fields->>g.field_name=field->>'statement' AND r.state='PUBLISHED'
              AND (g.revision=r.revision OR (g.continuous AND g.revision<=r.revision))
              AND a.starts=(field->>'validFrom')::timestamptz
              AND a.ends IS NOT DISTINCT FROM (field->>'validUntil')::timestamptz
              AND EXISTS (SELECT FROM memory_fragment f WHERE f.owner_id=g.owner_id AND f.source_id=g.source_id
                            AND f.source_version=g.source_version)
              AND NOT EXISTS (SELECT FROM memory_source_exclusion h WHERE h.scope='PASSAGE'
                                AND h.owner_id=g.owner_id AND h.source_id=g.source_id)
          )
    )
$$;

CREATE FUNCTION channel_reply_operations_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT NOT EXISTS (
        SELECT FROM conversation_message m
        JOIN conversation_memory_material d ON d.message_id=m.id
        WHERE m.turn_id=turn AND m.role='assistant'
          AND (NOT conversation_memory_operation_current(d.operation_id)
               OR NOT channel_group_memory_current(d.operation_id))
    )
$$;

CREATE FUNCTION channel_reply_memory_current(turn uuid) RETURNS boolean LANGUAGE sql STABLE AS $$
    SELECT channel_reply_operations_current(turn)
      AND NOT EXISTS (SELECT FROM channel_stale_read r WHERE r.turn_id=turn)
      AND NOT EXISTS (SELECT FROM conversation_message m WHERE m.turn_id=turn AND m.role='assistant'
                       AND NOT memory_background_current(m.id))
$$;

CREATE VIEW channel_activity AS
SELECT i.id, i.owner_id, h.conversation_id AS thread_id, h.title AS thread_title, h.kind AS thread_kind,
       i.turn_id AS turn, i.text, i.decision, i.decision_text, i.send_state, t.state AS turn_state, i.received_at,
       CASE WHEN main.owner_id=i.owner_id AND w.grant_version=main.fixture_tools_version THEN w.id END AS work_id,
       CASE WHEN main.owner_id=i.owner_id AND w.grant_version=main.fixture_tools_version THEN w.title END AS work_title,
       c.selected AND c.enabled AND c.version=i.grant_version AND h.available AND i.send_state IS DISTINCT FROM 'CANCELLED'
       AND CASE WHEN i.owner_turn THEN true
           WHEN i.reply_subscription_id IS NULL THEN c.receive_replies
              AND NOT EXISTS (SELECT FROM channel_subscription sub WHERE sub.conversation_id=h.conversation_id)
           ELSE coalesce(s.id=i.reply_subscription_id AND s.account_id=c.account_id AND s.reply_scope IS NOT NULL
               AND w.state IN ('ACTIVE','WAITING') AND main.owner_id=i.owner_id
               AND w.grant_version=main.fixture_tools_version,false)
       END AS reply_allowed, c.application
FROM channel_event i JOIN channel_resource h USING (owner_id,connection_id,thread_id)
JOIN channel_connection c ON c.id=i.connection_id LEFT JOIN conversation_turn t ON t.id=i.turn_id
LEFT JOIN channel_subscription s ON s.id=i.reply_subscription_id AND s.conversation_id=h.conversation_id
LEFT JOIN delegated_work w ON w.id=i.reply_work_id
LEFT JOIN conversation main ON main.id=w.main_id;
CREATE VIEW assistant_activity_record AS
SELECT id, owner_id, application, thread_id, thread_title, thread_kind, turn, text, decision,
       decision_text, send_state, turn_state, received_at, work_id, work_title, reply_allowed
FROM channel_activity
UNION ALL
SELECT d.id, main.owner_id, 'assistant', NULL, main.title, NULL, NULL, d.text, d.kind,
       NULL, NULL, NULL, d.created_at, w.id, w.title, false
FROM delegated_work_message d JOIN delegated_work w ON w.id=d.work_id
JOIN conversation main ON main.id=w.main_id AND main.fixture_tools_version=w.grant_version;
