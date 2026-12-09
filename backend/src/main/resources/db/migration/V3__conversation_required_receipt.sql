ALTER TABLE conversation_message
    ADD COLUMN required_tool_result uuid REFERENCES conversation_tool_call (operation_id);
