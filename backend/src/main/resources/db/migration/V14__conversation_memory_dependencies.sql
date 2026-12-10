-- Memory payloads stay on their originating tool exchange. Derived conversation
-- text carries the read version so that history and summaries can be rebuilt.
ALTER TABLE conversation_tool_call ADD COLUMN memory_version bigint;
ALTER TABLE conversation_message ADD COLUMN memory_version bigint;
ALTER TABLE conversation_message ADD COLUMN fork_source_id uuid;
CREATE INDEX conversation_fork_source ON conversation_message(fork_source_id) WHERE fork_source_id IS NOT NULL;
