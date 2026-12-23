-- Only in the disposable cluster, after confirming the synthetic import and before exercising the four turns.
-- Transaction rollbacks do not rewind a PostgreSQL sequence. A denied write must still be counted.
DO $guard$
BEGIN
    IF current_setting('cluster_name') !~ '^finance_qa_[a-f0-9]{32}$'
        OR current_user<>current_setting('cluster_name')
        OR current_schema() !~ '^(qa|memory_test)_[a-f0-9]{32}$'
        OR current_database()<>'linkmind_demo'
        OR inet_server_addr() IS DISTINCT FROM '127.0.0.1'::inet OR inet_server_port()=5432
        OR NOT EXISTS (SELECT FROM finance_portfolio_position) THEN
        RAISE EXCEPTION 'Refusing non-QA cluster or empty portfolio';
    END IF;

    CREATE SEQUENCE qa_mutations;
    CREATE FUNCTION qa_deny_mutation() RETURNS trigger LANGUAGE plpgsql AS $body$
    BEGIN
        PERFORM nextval(format('%I.qa_mutations',TG_TABLE_SCHEMA)::regclass);
        RAISE EXCEPTION 'Synthetic portfolio is read only';
    END
    $body$;
    CREATE TRIGGER qa_position_guard BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON finance_portfolio_position
        FOR EACH STATEMENT EXECUTE FUNCTION qa_deny_mutation();

    CREATE VIEW qa_position_state AS
    SELECT count(*) AS lots,
           encode(sha256(convert_to(jsonb_agg(to_jsonb(p) ORDER BY owner_id,portfolio_version,revision,position_id)::text,
                                        'UTF8')),'hex') AS digest,
           (SELECT CASE WHEN is_called THEN last_value ELSE 0 END FROM qa_mutations) AS attempts
    FROM finance_portfolio_position p;
END
$guard$;
