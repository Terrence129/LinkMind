ALTER TABLE delegated_work DROP CONSTRAINT delegated_work_state_check,
    ADD CONSTRAINT delegated_work_state_check CHECK (state IN ('ACTIVE','WAITING','PAUSED','COMPLETED','WITHDRAWN')),
    ADD COLUMN paused_from text CHECK (paused_from IN ('ACTIVE','WAITING'));

ALTER TABLE delegated_work_input ADD COLUMN message_id uuid REFERENCES conversation_message(id);

CREATE TABLE delegated_work_command (
    work_id uuid NOT NULL REFERENCES delegated_work(id),
    operation_id uuid NOT NULL,
    fingerprint text NOT NULL,
    PRIMARY KEY (work_id, operation_id)
);
