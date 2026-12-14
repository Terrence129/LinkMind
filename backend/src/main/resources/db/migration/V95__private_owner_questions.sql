-- The problem stays on its originating turn. A delivery attempt has its own key.
ALTER TABLE channel_owner_link ADD COLUMN question_mode text NOT NULL DEFAULT 'AUTO'
    CHECK (question_mode IN ('AUTO','PREFER','MUTE'));
ALTER TABLE channel_work_notice
    ADD COLUMN question_route text CHECK (question_route IN ('PREFERRED','RECENT','DEFAULT')),
    DROP CONSTRAINT channel_work_notice_check,
    ADD CHECK (
        num_nonnulls(work_message_id,reply_id,question_event,delivery_id)=1
        AND (work_message_id IS NULL OR work_message_id=id OR question_route IS NOT NULL)
        AND (reply_id IS NULL OR (reply_id=id AND origin_event IS NOT NULL))
        AND (question_event IS NULL OR (origin_event IS NULL AND (id=source_turn_id OR question_route IS NOT NULL)))
        AND (question_route IS NULL OR (origin_event IS NULL AND num_nonnulls(question_event,work_message_id)=1))
        AND ((delivery_id IS NULL AND delivery_state IS NULL AND delivery_text IS NULL)
          OR (delivery_id IS NOT NULL AND delivery_state IS NOT NULL AND delivery_text IS NOT NULL
            AND delivery_state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','SKIPPED'))));

-- A definite failure permits a different private route. Uncertainty never does.
CREATE UNIQUE INDEX channel_question_once ON channel_work_notice(source_turn_id)
    WHERE question_route IS NOT NULL AND state<>'FAILED';
CREATE UNIQUE INDEX channel_question_attempt ON channel_work_notice(source_turn_id,connection_id)
    WHERE question_route IS NOT NULL;
CREATE INDEX channel_question_pending ON channel_event(turn_id) WHERE decision='ASK' AND send_state IS NULL;
CREATE INDEX channel_work_question_pending ON delegated_work(last_turn_id) WHERE state='WAITING' AND question IS NOT NULL;
CREATE INDEX channel_owner_activity ON channel_event(connection_id,grant_version,received_at DESC) WHERE owner_turn;

-- One eligibility check for Activity, private answers, deduplication and dispatch.
CREATE VIEW channel_open_question AS
SELECT * FROM channel_activity
WHERE decision='ASK' AND send_state IS NULL AND reply_allowed AND channel_reply_memory_current(turn);

-- Eligibility for private notification is separate from the original reply/report authority.
-- Pre-upgrade pending questions retain their existing delivery policy.
CREATE VIEW channel_private_question AS
SELECT e.owner_id,e.turn_id,e.id AS question_event,NULL::uuid AS work_message_id,e.connection_id AS origin,a.application AS source
FROM channel_event e JOIN channel_open_question a ON a.id=e.id
JOIN conversation_tool_call t ON t.turn_id=e.turn_id AND t.tool='ask_owner' AND t.state='SUCCEEDED'
UNION ALL
SELECT m.owner_id,w.last_turn_id,NULL,d.id,b.connection_id,NULL
FROM delegated_work w JOIN conversation m ON m.id=w.main_id AND w.grant_version=m.fixture_tools_version
JOIN delegated_work_message d ON d.work_id=w.id AND d.version=w.version AND d.kind='QUESTION'
JOIN conversation_tool_call t ON t.operation_id=d.id AND t.state='SUCCEEDED'
    AND (t.tool='ask_owner' OR (t.tool='wait_for_work_input' AND t.definition_version>=2))
LEFT JOIN channel_work_destination b ON b.work_id=w.id
WHERE w.state='WAITING' AND w.question IS NOT NULL AND channel_reply_memory_current(w.last_turn_id)
    AND (b.work_id IS NULL OR EXISTS (SELECT FROM channel_current_work_destination c WHERE c.work_id=w.id));

CREATE VIEW channel_owner_destination AS
SELECT c.owner_id,c.id AS connection_id,c.version,c.application,l.thread_id,l.subject_id,l.question_mode,
       coalesce(x.expires_at,x.effective_at,'-infinity'::timestamptz) AS automatic_since
FROM channel_route c JOIN channel_owner_link l ON l.connection_id=c.id AND l.owner_id=c.owner_id
JOIN channel_thread h ON h.connection_id=c.id AND h.thread_id=l.thread_id
LEFT JOIN LATERAL (SELECT * FROM channel_control WHERE resource=h.conversation_id ORDER BY revision DESC LIMIT 1) x ON true
WHERE c.enabled AND c.can_initiate AND h.kind='direct' AND h.available
  AND l.subject_id IS NOT NULL AND l.question_mode<>'MUTE';
