-- 4735cd1 WorkMapper.runnableOwners and due, using the two synthetic owners.
SELECT DISTINCT owner_id FROM (
SELECT m.owner_id
FROM work_alarm a JOIN work_authorized w ON a.work_id=w.id
JOIN conversation m ON m.id=w.main_id
WHERE NOT a.consumed AND now()>=a.due_at AND w.state IN ('WAITING','ACTIVE')
UNION ALL SELECT m.owner_id FROM work_schedule s
JOIN work_authorized w ON w.id=s.work_id
JOIN conversation_available m ON m.id=w.main_id AND m.fixture_tools_version=w.grant_version
WHERE w.state IN ('WAITING','ACTIVE') AND NOT s.paused AND now()>=s.next_at
UNION ALL SELECT w.owner_id
FROM delegated_work w JOIN work_schedule s ON s.work_id=w.id
JOIN conversation_turn t ON t.id=w.last_turn_id
WHERE w.state='ACTIVE' AND t.state IN ('FAILED','INTERRUPTED','CANCELLED')
  AND NOT EXISTS(SELECT FROM conversation_turn live WHERE live.conversation_id=w.worker_id
      AND live.state IN ('RUNNING','QUEUED'))
  AND EXISTS(SELECT FROM work_authorized valid WHERE valid.id=w.id)
UNION ALL SELECT w.owner_id FROM work_trigger_policy p JOIN delegated_work w ON w.id=p.work_id
  WHERE p.expires_at<=now() AND w.state IN ('WAITING','ACTIVE','PAUSED')
UNION ALL SELECT f.owner_id FROM finance_followup f JOIN work_visible w ON w.id=f.work_id
  LEFT JOIN assistant_preferences p ON p.owner_id=f.owner_id
  WHERE f.ended_at IS NULL AND NOT coalesce(p.paused OR p.deleted,false)
    AND (f.expires_at<=now() OR (w.state='WAITING' AND f.next_due<=now()))
UNION ALL SELECT owner_id FROM conversation_notice
  WHERE state IN ('REVIEW','QUESTION','RUNNING','READY')
     OR
(EXISTS(SELECT FROM channel_active_turn live WHERE live.id=source_turn)
   AND state IS DISTINCT FROM returned_state AND (
    (work_id IS NOT NULL AND EXISTS(SELECT FROM work_visible w WHERE w.id=work_id)
       AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','DRAFT','ASSESS','SKIPPED'))
    OR (work_id IS NULL AND composition->>'reportToOrigin'='true'
        AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','SKIPPED'))))
) jobs WHERE owner_id IN (?,?);

SELECT a.id,a.work_id,a.reason,a.due_at,NULL::bigint AS revision
FROM work_alarm a JOIN work_authorized w ON a.work_id=w.id
JOIN conversation m ON m.id=w.main_id
WHERE NOT a.consumed AND now()>=a.due_at AND w.state IN ('WAITING','ACTIVE') AND m.owner_id=?
UNION ALL SELECT NULL,s.work_id,NULL,s.next_at,s.revision
FROM work_schedule s
JOIN work_authorized w ON w.id=s.work_id
JOIN conversation_available m ON m.id=w.main_id AND m.fixture_tools_version=w.grant_version
WHERE w.state IN ('WAITING','ACTIVE') AND NOT s.paused AND now()>=s.next_at AND m.owner_id=? ORDER BY due_at,work_id LIMIT 20;
