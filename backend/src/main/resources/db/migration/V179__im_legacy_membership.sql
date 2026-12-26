-- A pre-V177 COMPLETED task could be reopened after leaving and rejoining.
-- Pending status therefore cannot prove continuous membership. Remove only inferred
-- access for later entrants. The original event log and verified V177+ origins stay intact.
DELETE FROM im_delegation_member p
USING im_delegation_event e
WHERE p.task_id=e.task_id AND e.version=1 AND e.membership_epoch IS NULL AND p.first_seq>1;

-- Do not let an old proposal or Work link continue on a partially proven pair.
-- im_task_changed records revocation, clears temporary time windows and notifies the pair.
UPDATE im_delegation d SET state='CANCELED',action='REVOKED',actor=NULL,version=version+1,
       progress='无法核对原参与资格，请重新发起协作',result=NULL,
       initiator_confirmed=false,peer_confirmed=false,updated_at=clock_timestamp()
WHERE d.state IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
  AND EXISTS (SELECT FROM im_delegation_event e WHERE e.task_id=d.id
              AND e.version=1 AND e.membership_epoch IS NULL)
  AND (SELECT count(*) FROM im_task_access a WHERE a.task_id=d.id)<2;
