-- One owner request can consult the symbol directory and several fields on the same MCP credential.
-- Retain dispatch evidence and grant versions, never the query, provider response or credential.
CREATE TABLE finance_market_read (
    operation_id uuid REFERENCES conversation_tool_call(operation_id) ON DELETE CASCADE,
    dataset text NOT NULL,
    connection_id uuid NOT NULL REFERENCES app_connection(id),
    revision bigint NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at timestamptz,
    status text NOT NULL DEFAULT 'DISPATCHED',
    PRIMARY KEY(operation_id,dataset)
);

CREATE OR REPLACE VIEW connector_stale_read AS
SELECT r.operation_id FROM connector_read r JOIN app_connection c ON c.id=r.connection_id
WHERE c.status <> 'READY' OR r.revision <> c.version OR finance_restricted_endpoint(c.endpoint)
UNION ALL
SELECT r.operation_id FROM finance_market_read r JOIN app_connection c ON c.id=r.connection_id
WHERE c.status <> 'READY' OR r.revision <> c.version;
