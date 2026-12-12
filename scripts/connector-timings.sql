-- psql -X -v turn_id=<uuid> -d linkmind_demo -f scripts/connector-timings.sql
-- Only statuses, timings and sizes. Concurrent calls overlap, so measure the batch span.
\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL statement_timeout='5s';
WITH batches AS (
    SELECT turn_id,step,count(*) AS proposals,count(dispatched_at) AS admitted,
           count(*) FILTER (WHERE state='UNKNOWN') AS uncertain,
           count(*) FILTER (WHERE state='SKIPPED') AS skipped,
           count(*) FILTER (WHERE receipt->>'status'='FAILED' OR state='FAILED') AS failures,
           min(proposed_at) AS started,max(settled_at) AS finished,
           sum(pg_column_size(receipt)) AS receipt_bytes
    FROM conversation_tool_call WHERE turn_id=:'turn_id'::uuid GROUP BY turn_id,step
)
SELECT c.sequence,c.purpose,c.reason,round(extract(epoch FROM c.finished_at-c.started_at)*1000) AS model_ms,
       c.usage->>'input_tokens' AS input_tokens,
       c.usage#>>'{input_tokens_details,cached_tokens}' AS cached_tokens,
       b.proposals,b.admitted,b.uncertain,b.skipped,b.failures,
       round(extract(epoch FROM b.finished-b.started)*1000) AS batch_ms,b.receipt_bytes
FROM conversation_model_call c LEFT JOIN batches b ON c.turn_id=b.turn_id AND c.sequence=b.step
WHERE c.turn_id=:'turn_id'::uuid ORDER BY c.sequence;
COMMIT;
