-- Fixed reminders have no worker turn. After a fresh replacement, the old
-- deliveries must still be checked against the step that supplied their text.
-- Keep this check outside work_receipt_facts_current to avoid a graph cycle.
CREATE FUNCTION work_fixed_delivery_visible(report uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
DECLARE
    instruction uuid;
BEGIN
    SELECT coalesce((SELECT g.operation_id FROM work_goal_revision g
                     WHERE g.work_id=r.work_id AND g.revision<r.revision ORDER BY g.revision DESC LIMIT 1),
                    w.accepted_operation)
    INTO instruction FROM work_schedule_run r JOIN delegated_work w ON w.id=r.work_id WHERE r.id=report;
    IF instruction IS NULL THEN RETURN true; END IF;
    RETURN NOT EXISTS (
        SELECT FROM conversation_tool_call op JOIN conversation_turn t ON t.id=op.turn_id
        JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
        WHERE op.operation_id=instruction AND mc.assistant_message_id IN (SELECT work_restricted_messages(t.conversation_id)));
END $$;

ALTER FUNCTION work_report_current(uuid,boolean) RENAME TO work_report_scope_current;
CREATE FUNCTION work_report_current(report uuid,for_model boolean) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN work_report_scope_current(report,for_model) AND work_fixed_delivery_visible(report);
END $$;
