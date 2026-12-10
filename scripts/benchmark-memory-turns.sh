#!/bin/sh
# Compare the last pre-memory runtime to the working implementation using isolated schemas in linkmind_demo.
set -eu
cd "$(dirname "$0")/.."
mode=${1:---memory}
case "$mode" in --memory|--memory-live) ;; *) exit 2 ;; esac
base_ref=${LINKMIND_LATENCY_BASE_REV:-ae85032}
bench_dir=$(mktemp -d "${TMPDIR:-/tmp}/linkmind-latency.XXXXXX")
git archive "$base_ref" backend | tar -x -C "$bench_dir"
(cd "$bench_dir/backend" && ./mvnw -o -DskipTests package) >"$bench_dir/baseline-build.log" 2>&1
export LINKMIND_REPLAY_CASE=memory-latency
export LINKMIND_LATENCY_BASELINE_JAR="$bench_dir/backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
export PGPASSWORD="${LINKMIND_DB_PASSWORD:-}"
psql_bench() { psql -Xqw -v ON_ERROR_STOP=1 -h 127.0.0.1 -p "${LINKMIND_DB_PORT:-5432}" -U "${LINKMIND_DB_USER:-$(id -un)}" -d linkmind_demo -c "$1"; }
stages='baseline memory'
if [ "$mode" = --memory-live ]; then stages='baseline memory dreaming'; fi
for stage in $stages; do
    LINKMIND_LATENCY_SCHEMA="mem_latency_$(openssl rand -hex 10)"
    export LINKMIND_LATENCY_SCHEMA
    psql_bench "CREATE SCHEMA $LINKMIND_LATENCY_SCHEMA"
    trap 'psql_bench "DROP SCHEMA $LINKMIND_LATENCY_SCHEMA CASCADE" >"$bench_dir/cleanup.log" 2>&1' EXIT
    export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:${LINKMIND_DB_PORT:-5432}/linkmind_demo?currentSchema=$LINKMIND_LATENCY_SCHEMA"
    if [ "$stage" != baseline ]; then unset LINKMIND_LATENCY_BASELINE_JAR; fi
    if [ "$stage" = dreaming ]; then export LINKMIND_LATENCY_DREAMING=true; fi
    export LINKMIND_REPLAY_ARTIFACTS="$bench_dir/$stage"
    ./scripts/run-conversation-replay.sh "$mode"
    psql_bench "DROP SCHEMA $LINKMIND_LATENCY_SCHEMA CASCADE" >"$bench_dir/cleanup.log" 2>&1
    trap - EXIT
done
printf 'Timing evidence %s\n' "$bench_dir"
