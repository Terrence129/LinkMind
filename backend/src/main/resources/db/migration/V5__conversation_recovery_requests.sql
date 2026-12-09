CREATE TABLE conversation_recovery_request (
    conversation_id uuid NOT NULL REFERENCES conversation (id),
    operation_id uuid NOT NULL,
    interrupted_turn_id uuid NOT NULL,
    successor_turn_id uuid NOT NULL,
    PRIMARY KEY (conversation_id, operation_id),
    FOREIGN KEY (conversation_id, interrupted_turn_id) REFERENCES conversation_turn (conversation_id, id),
    FOREIGN KEY (conversation_id, successor_turn_id) REFERENCES conversation_turn (conversation_id, id)
);

INSERT INTO conversation_recovery_request (conversation_id, operation_id, interrupted_turn_id, successor_turn_id)
SELECT conversation_id, recovery_operation, resumed_from, id
FROM conversation_turn WHERE recovery_operation IS NOT NULL AND resumed_from IS NOT NULL;
