CREATE INDEX conversation_outstanding_dispatches ON conversation_tool_call (turn_id) WHERE state = 'DISPATCHED';
