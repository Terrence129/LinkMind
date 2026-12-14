-- psql -X -d linkmind_demo -f scripts/benchmark-entity-lookup.sql
-- Synthetic candidate lookup only. No application data or external calls.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_temp, pg_catalog;
SET LOCAL jit = off;
SET LOCAL statement_timeout = '90s';
SHOW server_version;
CREATE TEMP TABLE notes(owner_id text, item_id uuid PRIMARY KEY, entities jsonb);
CREATE TEMP TABLE refs(owner_id text, entity_id uuid, item_id uuid);
CREATE TEMP TABLE timings(n int, matches int, method text, sample int, ms double precision, bytes bigint);
DO $$
DECLARE
    n int;
    i int;
    k int;
    pos int;
    started timestamptz;
    ids uuid[];
    expected uuid[];
    target uuid;
    expected_size int;
    plans text[] := ARRAY[
        'SELECT array_agg(item_id ORDER BY item_id) FROM notes CROSS JOIN LATERAL jsonb_to_recordset(entities) e(id uuid) WHERE owner_id=$1 AND e.id=$2',
        'SELECT array_agg(item_id ORDER BY item_id) FROM notes WHERE owner_id=$1 AND entities @> jsonb_build_array(jsonb_build_object(''id'',$2))',
        'SELECT array_agg(item_id ORDER BY item_id) FROM refs WHERE owner_id=$1 AND entity_id=$2'
    ];
    methods text[] := ARRAY['expand','containment','references'];
    sizes bigint[];
BEGIN
    FOREACH n IN ARRAY ARRAY[1000,10000,100000] LOOP
        TRUNCATE notes,refs;
        INSERT INTO notes
        SELECT 'demo',md5(seq::text)::uuid,jsonb_build_array(
            jsonb_build_object('id',md5('subject-'||((seq-1)%(n/100)))::uuid,'kind','person','role','guest'),
            jsonb_build_object('id',md5('project-'||(seq%10))::uuid,'kind','project','role','project'))
        FROM generate_series(1,n) AS s(seq);
        INSERT INTO refs SELECT owner_id,e.id,item_id FROM notes CROSS JOIN LATERAL jsonb_to_recordset(entities) e(id uuid);
        CREATE INDEX note_ids ON notes USING gin(entities jsonb_path_ops);
        CREATE UNIQUE INDEX by_entity ON refs(owner_id,entity_id,item_id);
        ANALYZE notes;
        ANALYZE refs;
        sizes := ARRAY[0::bigint,pg_relation_size('note_ids'),pg_total_relation_size('refs')];
        FOREACH target IN ARRAY ARRAY[md5('subject-0')::uuid,md5('project-0')::uuid] LOOP
            IF n=1000 AND target=md5('project-0')::uuid THEN CONTINUE; END IF;
            expected_size := CASE WHEN target=md5('subject-0')::uuid THEN 100 ELSE n/10 END;
            -- Warm each path once, then rotate measurement order equally.
            FOR i IN 0..30 LOOP
                FOR pos IN 0..2 LOOP
                    k := (i+pos)%3+1;
                    started := clock_timestamp();
                    EXECUTE plans[k] INTO ids USING 'demo',target;
                    INSERT INTO timings VALUES(n,expected_size,methods[k],i,extract(epoch FROM clock_timestamp()-started)*1000,sizes[k]);
                    IF i=0 AND k=1 THEN expected := ids; END IF;
                    IF cardinality(ids) IS DISTINCT FROM expected_size OR ids IS DISTINCT FROM expected THEN
                        RAISE EXCEPTION 'Incorrect results for % at %',methods[k],n;
                    END IF;
                END LOOP;
            END LOOP;
        END LOOP;
        DROP INDEX pg_temp.note_ids,pg_temp.by_entity;
    END LOOP;
END $$;
SELECT n,matches,method,round(percentile_cont(0.5) WITHIN GROUP (ORDER BY ms)::numeric,3) AS median_ms,
    round(percentile_cont(0.95) WITHIN GROUP (ORDER BY ms)::numeric,3) AS p95_ms,
    pg_size_pretty(max(bytes)) AS additional_storage
FROM timings WHERE sample>0 GROUP BY n,matches,method ORDER BY n,matches,method;
ROLLBACK;
