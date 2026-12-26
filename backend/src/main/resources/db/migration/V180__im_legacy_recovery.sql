-- V179 can already have committed. Do not depend on a pre-migration backup,
-- transaction IDs or the execution order of Flyway batches. Freeze the evidence
-- through the ACL repair and the final versioned writes.
LOCK TABLE im_room, im_member, im_agent_grant, im_contact, im_message, im_delegation,
    im_delegation_event, im_delegation_member, im_work_subscription IN SHARE ROW EXCLUSIVE MODE;

-- One durable decision per pre-V177 task. No text, availability, or copied grants.
-- This is an upgrade report only. Normal access continues through im_task_access.
CREATE TABLE im_legacy_review (
    task_id uuid PRIMARY KEY REFERENCES im_delegation ON DELETE CASCADE,
    version_before bigint NOT NULL,
    initiator_first_seq bigint,
    peer_first_seq bigint,
    initiator_proof text NOT NULL,
    peer_proof text NOT NULL,
    decision text NOT NULL
);

-- first_seq points at the system message committed with this invitation.
-- It advances on every rejoin. Compare it with the *original* submission,
-- never with the last amendment, a later episode or V179's cancellation.
WITH legacy AS (
    SELECT d.*, r.membership_epoch, r.latest_seq, r.kind, origin.at AS submitted_at,
           origin.action='SUBMIT' AND origin.state='SUBMITTED' AND origin.actor=d.initiator
           AND last_event.state=d.state AND last_event.action=d.action AND last_event.episode=d.episode
           AND last_event.actor IS NOT DISTINCT FROM d.actor
           AND (SELECT count(*) FROM im_delegation_event e WHERE e.task_id=d.id
                AND e.version BETWEEN 1 AND d.version AND e.at BETWEEN origin.at AND last_event.at)=d.version
           AS intact,
           -- Verify the exact system-authored V179 event and V175 commitment.
           -- Ordinary revocations also say REVOKED but must never reopen.
           d.state='CANCELED' AND d.action='REVOKED' AND d.actor IS NULL
           AND previous.state IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
           AND previous.episode=d.episode AND previous.at<last_event.at
           AND previous.start_at IS NOT DISTINCT FROM d.start_at
           AND previous.end_at IS NOT DISTINCT FROM d.end_at
           AND last_event.artifact_digest=encode(sha256(convert_to(jsonb_build_array(d.goal,d.scope,
               '无法核对原参与资格，请重新发起协作',NULL,
               extract(epoch FROM d.start_at),extract(epoch FROM d.end_at))::text,'UTF8')),'hex')
           AS v179,
           last_event.membership_epoch=r.membership_epoch AS same_room,
           last_event.initiator_grant_version AS grant_a, last_event.peer_grant_version AS grant_b,
           previous.state AS prior_state
    FROM im_delegation d
    JOIN im_room r ON r.id=d.room_id
    LEFT JOIN im_delegation_event origin ON origin.task_id=d.id AND origin.version=1
    LEFT JOIN im_delegation_event last_event ON last_event.task_id=d.id AND last_event.version=d.version
    LEFT JOIN im_delegation_event previous ON previous.task_id=d.id AND previous.version=d.version-1
    WHERE origin.membership_epoch IS NULL
), participant AS (
    SELECT d.id, p.owner, m.first_seq,
        CASE WHEN a.owner IS NOT NULL THEN 'EXISTING'
             WHEN d.intact IS NOT TRUE THEN 'INCOMPLETE_LOG'
             WHEN m.owner IS NULL THEN 'LEFT_ROOM'
             WHEN m.first_seq=1 OR d.kind<>'GROUP' OR m.first_seq>d.latest_seq
                  OR j.id IS NULL THEN 'MISSING_JOIN'
             WHEN j.created_at>=d.submitted_at THEN 'LATER_MEMBERSHIP'
             ELSE 'VERIFIED_JOIN' END AS proof,
        g.mode='ACTIVE' AND g.version=p.expected AND u.enabled
            AND g.from_seq>m.first_seq AND g.from_seq<=d.latest_seq+1
            AND (m.first_seq=1 OR g.granted_at>j.created_at)
            AND g.granted_at<d.submitted_at
            AND NOT EXISTS (SELECT FROM im_contact c WHERE c.owner=p.owner AND c.peer=p.other
                            AND (c.blocked OR c.updated_at>=d.submitted_at))
            AS uninterrupted
    FROM legacy d
    CROSS JOIN LATERAL (VALUES (d.initiator,d.peer,d.grant_a),(d.peer,d.initiator,d.grant_b))
        AS p(owner,other,expected)
    JOIN user_account u ON u.id=p.owner
    JOIN im_agent_grant g ON g.room_id=d.room_id AND g.owner=p.owner
    LEFT JOIN im_task_access a ON a.task_id=d.id AND a.owner=p.owner
    LEFT JOIN im_member m ON m.room_id=d.room_id AND m.owner=p.owner
    LEFT JOIN im_message j ON j.room_id=m.room_id AND j.seq=m.first_seq AND j.kind='SYSTEM'
        AND j.sender_kind='HUMAN' AND j.request_hash='' AND j.recalled_at IS NULL
)
INSERT INTO im_legacy_review
SELECT d.id, d.version, a.first_seq, b.first_seq, a.proof, b.proof,
    CASE WHEN a.proof='EXISTING' AND b.proof='EXISTING' THEN 'UNCHANGED'
         WHEN a.proof NOT IN ('EXISTING','VERIFIED_JOIN') OR b.proof NOT IN ('EXISTING','VERIFIED_JOIN')
              THEN 'ISOLATED'
         WHEN d.v179 IS NOT TRUE THEN 'HISTORY'
         WHEN least(d.expires_at,d.start_at)<=clock_timestamp() THEN 'EXPIRED'
         WHEN (d.same_room AND a.uninterrupted AND b.uninterrupted) IS NOT TRUE THEN 'AUTH_CHANGED'
         WHEN d.prior_state='SUBMITTED' THEN 'REVIEW_INVITATION'
         ELSE 'RESUBMIT' END
FROM legacy d JOIN participant a ON a.id=d.id AND a.owner=d.initiator
              JOIN participant b ON b.id=d.id AND b.owner=d.peer;

-- Repair human history independently for each proven participant. A missing
-- counterparty still prevents amendments. Never reactivate an old Work choice.
UPDATE im_work_subscription s SET stopped_at=clock_timestamp()
FROM im_legacy_review q
WHERE q.task_id=s.task_id AND q.decision<>'UNCHANGED' AND s.stopped_at IS NULL;

INSERT INTO im_delegation_member(task_id,owner,first_seq)
SELECT d.id,p.owner,p.first_seq
FROM im_legacy_review q JOIN im_delegation d ON d.id=q.task_id
CROSS JOIN LATERAL (VALUES (d.initiator,q.initiator_first_seq,q.initiator_proof),
                           (d.peer,q.peer_first_seq,q.peer_proof)) AS p(owner,first_seq,proof)
WHERE p.proof='VERIFIED_JOIN';

-- The old proposal body and private windows may have been erased by V179.
-- Keep the deadline, but require fresh input in a new episode. im_task_changed
-- appends a distinct system event with current scope. Never rewrite the log.
WITH recovered AS (
    UPDATE im_delegation d SET version=d.version+1, episode=gen_random_uuid(),
        state=CASE WHEN q.decision='REVIEW_INVITATION' THEN 'SUBMITTED' ELSE 'WORKING' END,
        action='RECOVERED', actor=NULL, updated_at=clock_timestamp(),
        progress=CASE WHEN q.decision='REVIEW_INVITATION'
            THEN '升级后已恢复委托，请受邀方核对后决定是否接受。如需约时间，请重新提供时段。'
            ELSE '升级后已恢复协作，请重新提交方案或空闲时段。新方案需要双方重新确认。' END,
        start_at=NULL, end_at=NULL, result=NULL, initiator_confirmed=false, peer_confirmed=false
    FROM im_legacy_review q
    WHERE d.id=q.task_id AND d.version=q.version_before AND q.decision IN ('REVIEW_INVITATION','RESUBMIT')
      AND least(d.expires_at,d.start_at)>clock_timestamp()
    RETURNING d.id
)
UPDATE im_legacy_review q SET decision='EXPIRED'
WHERE q.decision IN ('REVIEW_INVITATION','RESUBMIT') AND NOT EXISTS (SELECT FROM recovered WHERE id=q.task_id);
