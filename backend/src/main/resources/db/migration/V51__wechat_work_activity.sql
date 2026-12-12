CREATE TABLE delegated_work_wechat_source (
    id uuid PRIMARY KEY,
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    conversation_id uuid NOT NULL UNIQUE REFERENCES wechat_thread(conversation_id),
    account_id text NOT NULL,
    reply_scope text
);
CREATE INDEX delegated_work_wechat_by_work ON delegated_work_wechat_source (work_id);

ALTER TABLE wechat_inbox
    ADD COLUMN received_at timestamptz,
    ADD COLUMN work_id uuid REFERENCES delegated_work(id),
    ADD COLUMN watch_id uuid,
    ADD CHECK ((work_id IS NULL) = (watch_id IS NULL));

UPDATE wechat_inbox inbox SET received_at = turn.created_at
FROM conversation_turn turn WHERE turn.id = inbox.turn_id;

ALTER TABLE wechat_inbox ALTER COLUMN received_at SET DEFAULT now(), ALTER COLUMN received_at SET NOT NULL;
CREATE INDEX wechat_activity_recent ON wechat_inbox (owner_id, received_at DESC, id DESC);
CREATE INDEX wechat_activity_work ON wechat_inbox (owner_id, work_id, received_at DESC, id DESC) WHERE work_id IS NOT NULL;
CREATE INDEX wechat_activity_questions ON wechat_inbox (owner_id, received_at DESC, id DESC) WHERE decision = 'ASK';

CREATE VIEW wechat_work_activity AS
SELECT i.id, i.owner_id, h.conversation_id AS thread_id, h.title AS thread_title, h.kind AS thread_kind,
       i.turn_id AS turn, i.text, i.decision, i.decision_text, i.send_state, t.state AS turn_state, i.received_at,
       CASE WHEN main.owner_id = i.owner_id AND w.grant_version = main.fixture_tools_version THEN w.id END AS work_id,
       CASE WHEN main.owner_id = i.owner_id AND w.grant_version = main.fixture_tools_version THEN w.title END AS work_title,
       c.enabled AND c.version = i.grant_version AND h.available AND i.send_state IS DISTINCT FROM 'CANCELLED' AND CASE
           WHEN i.owner_turn THEN true
           WHEN i.watch_id IS NULL THEN s.id IS NULL
           ELSE coalesce(s.id = i.watch_id AND s.account_id = c.account_id AND s.reply_scope IS NOT NULL
               AND w.state IN ('ACTIVE', 'WAITING') AND main.owner_id = i.owner_id
               AND w.grant_version = main.fixture_tools_version, false)
       END AS reply_allowed
FROM wechat_inbox i JOIN wechat_thread h USING (owner_id, thread_id)
JOIN wechat_connection c USING (owner_id) JOIN conversation_turn t ON t.id = i.turn_id
LEFT JOIN delegated_work_wechat_source s ON s.conversation_id = h.conversation_id
LEFT JOIN delegated_work w ON w.id = i.work_id
LEFT JOIN conversation main ON main.id = w.main_id;

CREATE VIEW assistant_activity_record AS
SELECT id, owner_id, 'wechat'::text AS application, thread_id, thread_title, thread_kind, turn, text, decision,
       decision_text, send_state, turn_state, received_at, work_id, work_title, reply_allowed
FROM wechat_work_activity
UNION ALL
SELECT d.id, main.owner_id, 'assistant', NULL, main.title, NULL, NULL, d.text, d.kind,
       NULL, NULL, NULL, d.created_at, w.id, w.title, false
FROM delegated_work_message d JOIN delegated_work w ON w.id = d.work_id
JOIN conversation main ON main.id = w.main_id AND main.fixture_tools_version = w.grant_version;
