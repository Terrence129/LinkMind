#!/bin/sh
# Run with isolated loopback processes. Test records are kept in linkmind_demo.
set -eu
cd "$(dirname "$0")/.."
root=$(pwd)
mode=${1:---text}
case "$mode" in
    --finance-matrix)
        # Enumerate pending cases only. No browser, service, or database is needed.
        shift
        exec python3 scripts/replay-finance/matrix.py "$@"
        ;;
    --text|--tools|--live|--web-live|--catalog|--runtime|--compact-live|--delivery|--delivery-live|--inflight|--inflight-live|--memory|--memory-live|--memory-quality-live) ;;
    *) printf 'Usage: %s [--text|--tools|--live|--web-live|--catalog|--runtime|--compact-live|--delivery|--delivery-live|--inflight|--inflight-live|--memory|--memory-live|--memory-quality-live|--finance-matrix [--all|CASE...]]\n' "$0" >&2; exit 2 ;;
esac
if [ "${LINKMIND_REPLAY_PART:-}" = automation ] || [ "${LINKMIND_REPLAY_PART:-}" = automation-memory ]; then
    case "${LINKMIND_DB_PORT:-}" in ''|5432|*[!0-9]*) echo 'Use an isolated, non-default PostgreSQL port for automation replay.' >&2; exit 2;; esac
    export LINKMIND_REPLAY_NAMESPACE=$(node -e 'console.log(crypto.randomUUID())')
fi
if ! node scripts/replay-conversations.mjs --check-browser; then
    printf 'Replay requires Playwright and Chromium. From any directory, run:\n' >&2
    printf '  npm --prefix "%s/frontend" ci\n' "$root" >&2
    printf '  "%s/frontend/node_modules/.bin/playwright-core" install chromium\n' "$root" >&2
    if [ -n "${LINKMIND_PLAYWRIGHT:-}${LINKMIND_CHROMIUM:-}" ]; then
        printf 'Check your LINKMIND_PLAYWRIGHT or LINKMIND_CHROMIUM override before retrying.\n' >&2
    fi
    exit 1
fi
logs=$(mktemp -d "${TMPDIR:-/tmp}/linkmind-conversations.XXXXXX")
pids=''
account_schema=''
replay_sql() {
    PGPASSWORD="${LINKMIND_DB_PASSWORD:-}" psql -X -w -v ON_ERROR_STOP=1 -h 127.0.0.1 -p "${LINKMIND_DB_PORT:-5432}" \
        -U "${LINKMIND_DB_USER:-$(id -un)}" -d linkmind_demo -c "$1"
}
cleanup() {
    for pid in $pids; do
        kill -TERM "$pid" 2>/dev/null || true
    done
    if [ -n "$account_schema" ]; then
        wait || true
        replay_sql "DROP SCHEMA $account_schema CASCADE" > "$logs/account-cleanup.log" 2>&1
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

: "${JAVA_HOME:=$(/usr/libexec/java_home -v 21)}"
export JAVA_HOME
export LINKMIND_DB_NAME=linkmind_demo
export LINKMIND_OPENAI_NATIVE_STEERING=${LINKMIND_OPENAI_NATIVE_STEERING:-false}
export LINKMIND_CUSTOM_CONTEXT_WINDOW=${LINKMIND_CUSTOM_CONTEXT_WINDOW:-131072}
export LINKMIND_CUSTOM_MAX_OUTPUT=${LINKMIND_CUSTOM_MAX_OUTPUT:-16384}
export LINKMIND_REPLAY_PASSWORD_A="$(openssl rand -hex 18)"
export LINKMIND_REPLAY_PASSWORD_B="$(openssl rand -hex 18)"
export LINKMIND_REPLAY_CONTROL_KEY="$(openssl rand -hex 18)"
web_port=${LINKMIND_REPLAY_WEB_PORT:-5173}
normal_web_port=${LINKMIND_REPLAY_NORMAL_WEB_PORT:-5174}
http_port=${LINKMIND_REPLAY_HTTP_PORT:-8080}
peer_port=${LINKMIND_REPLAY_PEER_HTTP_PORT:-8082}
normal_port=${LINKMIND_REPLAY_NORMAL_HTTP_PORT:-8083}
fixture_port=${LINKMIND_REPLAY_FIXTURE_PORT:-9091}
export LINKMIND_REPLAY_WEB="http://127.0.0.1:$web_port"
export LINKMIND_REPLAY_PEER_HTTP="http://127.0.0.1:$peer_port"
export LINKMIND_NORMAL_WEB="http://127.0.0.1:$normal_web_port"
export LINKMIND_REPLAY_FIXTURE="http://127.0.0.1:$fixture_port"
export LINKMIND_REPLAY_ARTIFACTS="${LINKMIND_REPLAY_ARTIFACTS:-$logs/browser}"

if ! PGPASSWORD="${LINKMIND_DB_PASSWORD:-}" psql -X -w -h 127.0.0.1 -p "${LINKMIND_DB_PORT:-5432}" \
        -U "${LINKMIND_DB_USER:-$(id -un)}" -d linkmind_demo -c 'SELECT 1;' > "$logs/database.log" 2>&1; then
    printf 'Cannot connect to linkmind_demo. See %s/database.log\n' "$logs" >&2
    exit 1
fi
peer=false
if [ "$mode" = --text ] || [ "$mode" = --tools ] \
    || { [ "$mode" = --runtime ] && [ "${LINKMIND_REPLAY_CASE:-}" = stream ]; }; then peer=true; fi
ports="$web_port $http_port"
if [ "$mode" != --catalog ] && [ "$mode" != --web-live ]; then ports="$ports $fixture_port"; fi
if [ "$mode" = --text ]; then ports="$ports $normal_web_port $normal_port"; fi
if [ "$peer" = true ]; then ports="$ports $peer_port"; fi
for port in $ports; do
    if lsof -ti "TCP:$port" -sTCP:LISTEN >/dev/null 2>&1; then
        printf 'Port %s is already in use. Set the corresponding LINKMIND_REPLAY_*_PORT.\n' "$port" >&2
        exit 1
    fi
done
replay_jar=${LINKMIND_REPLAY_JAR:-}
if [ "$mode" = --memory-quality-live ]; then replay_jar=${replay_jar:-${LINKMIND_QUALITY_JAR:-}}; fi
if [ "${LINKMIND_REPLAY_CASE:-}" = memory-latency ] && [ -n "${LINKMIND_LATENCY_BASELINE_JAR:-}" ]; then
    : "${LINKMIND_LATENCY_SCHEMA:?Use the isolated latency schema}"
    replay_jar=$LINKMIND_LATENCY_BASELINE_JAR
fi
if [ -n "$replay_jar" ]; then
    test -r "$replay_jar" || { echo "Cannot read replay jar" >&2; exit 1; }
else
    (cd backend && ./mvnw verify) > "$logs/build.log" 2>&1 || {
        cat "$logs/build.log" >&2
        exit 1
    }
fi
if [ ! -f frontend/node_modules/vite/bin/vite.js ]; then
    printf 'Install frontend dependencies with (cd frontend && npm ci).\n' >&2
    exit 1
fi

start() {
    label=$1
    shift
    "$@" > "$logs/$label.log" 2>&1 &
    last_pid=$!
    pids="$pids $last_pid"
}

jar="$logs/linkmind-backend.jar"
if [ -n "$replay_jar" ]; then
    cp "$replay_jar" "$jar"
    shasum -a 256 "$jar" > "$logs/backend.sha256"
else
    cp "$root/backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar" "$jar"
fi
export LINKMIND_MODEL_URL="$LINKMIND_REPLAY_FIXTURE/v1/chat/completions"
export LINKMIND_MODEL_PROTOCOL=compatible-text
export LINKMIND_MODEL_PROVIDER=fixture
export LINKMIND_MODEL_ID=replay-alpha
export LINKMIND_MODEL_KEY="$LINKMIND_REPLAY_CONTROL_KEY"
export LINKMIND_ALT_MODEL_URL="$LINKMIND_MODEL_URL"
export LINKMIND_ALT_MODEL_PROVIDER=fixture
export LINKMIND_ALT_MODEL_ID=replay-beta
export LINKMIND_ALT_MODEL_PROTOCOL=compatible-text
export LINKMIND_ALT_MODEL_KEY="$LINKMIND_MODEL_KEY"
export LINKMIND_STREAM_IDLE_SECONDS=18
export LINKMIND_TOOL_FIXTURE_ORIGIN=''
profile=replay
export LINKMIND_DREAMING_ENABLED=${LINKMIND_DREAMING_ENABLED:-false}
if [ "$mode" = --delivery ]; then
    case "${LINKMIND_REPLAY_PART:-}" in
        runtime-import|runtime-contracts)
            export LINKMIND_REPLAY_NAMESPACE=$(node -e 'console.log(crypto.randomUUID())')
            if [ "$LINKMIND_REPLAY_PART" = runtime-import ]; then export LINKMIND_DREAMING_ENABLED=true; fi
            ;;
    esac
fi
if [ "$mode" = --memory ] || [ "$mode" = --memory-live ] || [ "$mode" = --memory-quality-live ] || [ "${LINKMIND_REPLAY_PART:-}" = worker-memory ]; then
    export LINKMIND_REPLAY_NAMESPACE=$(node -e 'console.log(crypto.randomUUID())')
fi
if [ "$mode" = --memory-live ] || [ "$mode" = --memory-quality-live ]; then export LINKMIND_DREAMING_ENABLED=true; fi
if [ "$mode" = --memory ] || [ "$mode" = --memory-live ] || [ "$mode" = --memory-quality-live ] || [ "$mode" = --tools ] || [ "$mode" = --live ] || [ "$mode" = --runtime ] || [ "$mode" = --compact-live ] || [ "$mode" = --delivery ] || [ "$mode" = --delivery-live ] || [ "$mode" = --inflight ] || [ "$mode" = --inflight-live ]; then
    export LINKMIND_TOOL_FIXTURE_ORIGIN="$LINKMIND_REPLAY_FIXTURE"
    export LINKMIND_MODEL_REASONING_EFFORTS=low,medium,high,xhigh,max
    export LINKMIND_ALT_MODEL_REASONING_EFFORTS=none,low,high,max
    export LINKMIND_MODEL_PROTOCOL=openai-responses
    export LINKMIND_MODEL_URL="$LINKMIND_REPLAY_FIXTURE/v1/responses"
    export LINKMIND_MODEL_PROVIDER=OpenAI
    export LINKMIND_ALT_MODEL_PROVIDER=DeepSeek
    export LINKMIND_ALT_MODEL_PROTOCOL=deepseek-chat
    export LINKMIND_MAX_STEPS=8
    export LINKMIND_TURN_TIMEOUT_SECONDS=12
fi
if [ "$mode" = --memory ]; then
    export LINKMIND_TURN_TIMEOUT_SECONDS=60
fi
if [ "$mode" = --delivery ] && [ "${LINKMIND_REPLAY_PART:-}" = work-controls ]; then
    export LINKMIND_TURN_TIMEOUT_SECONDS=75 LINKMIND_STREAM_IDLE_SECONDS=75
fi
if [ "$mode" = --memory-live ] || [ "$mode" = --memory-quality-live ] || [ "$mode" = --live ] || [ "$mode" = --compact-live ] || [ "$mode" = --delivery-live ] || [ "$mode" = --inflight-live ]; then
    : "${OPENAI_API_KEY:?Set OPENAI_API_KEY}"
    : "${DEEPSEEK_API_KEY:?Set DEEPSEEK_API_KEY}"
    : "${LINKMIND_OPENAI_MODEL:?Set LINKMIND_OPENAI_MODEL}"
    : "${LINKMIND_DEEPSEEK_MODEL:?Set LINKMIND_DEEPSEEK_MODEL}"
    profile=model-integration
    export LINKMIND_MODEL_URL=https://api.openai.com/v1/responses
    export LINKMIND_ALT_MODEL_URL=https://api.deepseek.com/chat/completions
    export LINKMIND_MODEL_ID="$LINKMIND_OPENAI_MODEL"
    export LINKMIND_ALT_MODEL_ID="$LINKMIND_DEEPSEEK_MODEL"
    export LINKMIND_MODEL_KEY="$OPENAI_API_KEY"
    export LINKMIND_ALT_MODEL_KEY="$DEEPSEEK_API_KEY"
    export LINKMIND_STREAM_IDLE_SECONDS=90
    export LINKMIND_TURN_TIMEOUT_SECONDS=300
    export LINKMIND_MODEL_TRACE="$logs/model-requests.ndjson"
fi

if [ "$mode" = --memory-live ]; then
    # Lifecycle uses the product's configured step, wall-clock and idle defaults.
    unset LINKMIND_MAX_STEPS LINKMIND_TURN_TIMEOUT_SECONDS LINKMIND_STREAM_IDLE_SECONDS
fi
if [ "${LINKMIND_REPLAY_CASE:-}" = memory-latency ]; then
    export LINKMIND_DREAMING_ENABLED=${LINKMIND_LATENCY_DREAMING:-false}
    if [ -n "${LINKMIND_LATENCY_BASELINE_JAR:-}" ]; then unset LINKMIND_REPLAY_NAMESPACE; fi
fi
if [ "${LINKMIND_REPLAY_CASE:-}" = runtime-eval ]; then
    case "$mode" in
        --live|--tools) ;;
        *) echo 'runtime-eval requires --tools or --live' >&2; exit 2 ;;
    esac
    export LINKMIND_REPLAY_NAMESPACE=$(node -e 'console.log(crypto.randomUUID())')
    export LINKMIND_MAX_STEPS=2 LINKMIND_OUTPUT_TOKENS=1024 LINKMIND_TURN_TIMEOUT_SECONDS=90
    export LINKMIND_OPENAI_REASONING=high LINKMIND_DREAMING_ENABLED=false
    if [ "$mode" = --live ] && { [ "$LINKMIND_MODEL_ID" != gpt-6.1-terra ] || [ "$LINKMIND_ALT_MODEL_ID" != deepseek-flash ]; }; then
        echo 'runtime-eval expects gpt-6.1-terra and deepseek-flash' >&2; exit 2
    fi
fi
if [ "$mode" = --live ] && [ "${LINKMIND_REPLAY_CASE:-}" = runtime-smoke ]; then
    export LINKMIND_MAX_STEPS=2 LINKMIND_OUTPUT_TOKENS=1024 LINKMIND_TURN_TIMEOUT_SECONDS=90
    export LINKMIND_OPENAI_REASONING=high LINKMIND_DREAMING_ENABLED=false
fi
if [ "$mode" = --delivery-live ]; then
    export LINKMIND_REPLAY_EOF_MARKER="接续-$(openssl rand -hex 10)"
fi

if [ "$mode" = --runtime ]; then
    export LINKMIND_TURN_TIMEOUT_SECONDS=60 LINKMIND_WORKER_LEASE_SECONDS=4
    # Reserve enough of the fixture's compact window for the declared tools and system input.
    export LINKMIND_OUTPUT_TOKENS=${LINKMIND_OUTPUT_TOKENS:-1024}
    export LINKMIND_EVENT_CLEANUP=true LINKMIND_EVENT_CLEANUP_INTERVAL_MS=200 LINKMIND_EVENT_REPLAY_SECONDS=2
    export LINKMIND_EVENT_CLEANUP_SCOPE=$(node -e 'console.log(crypto.randomUUID())')
    export LINKMIND_MODEL_CAPABILITIES='[{"provider":"OpenAI","model":"replay-alpha","capacity":{"window":11000,"maxOutput":4096,"inputPerMillion":100,"outputPerMillion":100}},{"provider":"DeepSeek","model":"replay-beta","capacity":{"window":11000,"maxOutput":4096,"inputPerMillion":100,"outputPerMillion":100}}]'

fi
if [ "$mode" = --compact-live ]; then
    export LINKMIND_MODEL_CAPABILITIES=$(node -e '
        const capacity = {window:13000,maxOutput:8192};
        console.log(JSON.stringify([{provider:"OpenAI",model:process.env.LINKMIND_MODEL_ID,capacity},
            {provider:"DeepSeek",model:process.env.LINKMIND_ALT_MODEL_ID,capacity}]));
    ')
fi
# A normal-profile test must never service the owner's real tasks or leave registered users behind.
if [ "$mode" = --text ] || [ "$mode" = --catalog ]; then
    candidate="account_replay_$(openssl rand -hex 12)"
    replay_sql "CREATE SCHEMA $candidate" >/dev/null
    account_schema=$candidate
    account_url="jdbc:postgresql://127.0.0.1:${LINKMIND_DB_PORT:-5432}/linkmind_demo?currentSchema=$account_schema"
fi
if [ "$mode" = --web-live ]; then
    profile=model-integration
    export LINKMIND_REPLAY_NAMESPACE=$(node -e 'console.log(crypto.randomUUID())')
    export LINKMIND_MODEL_PROVIDER=OpenAI LINKMIND_MODEL_PROTOCOL=openai-responses
    export LINKMIND_MODEL_URL=https://api.openai.com/v1/responses LINKMIND_MODEL_KEY='${OPENAI_API_KEY}'
    export LINKMIND_MODEL_ID="${LINKMIND_OPENAI_MODEL:-gpt-6.1-terra}"
    export LINKMIND_ALT_MODEL_PROVIDER=DeepSeek LINKMIND_ALT_MODEL_PROTOCOL=deepseek-chat
    export LINKMIND_ALT_MODEL_URL=https://api.deepseek.com/chat/completions LINKMIND_ALT_MODEL_KEY='${DEEPSEEK_API_KEY}'
    export LINKMIND_ALT_MODEL_ID="${LINKMIND_DEEPSEEK_MODEL:-deepseek-flash}"
    export LINKMIND_STREAM_IDLE_SECONDS=90 LINKMIND_TURN_TIMEOUT_SECONDS=120 LINKMIND_MAX_STEPS=8
    export LINKMIND_MODEL_TRACE="$logs/model-requests.ndjson"
elif [ "$mode" = --catalog ]; then
    profile=default
    export LINKMIND_MODEL_URL='' LINKMIND_MODEL_PROVIDER='' LINKMIND_MODEL_ID='' LINKMIND_MODEL_KEY=''
    export LINKMIND_ALT_MODEL_URL='' LINKMIND_ALT_MODEL_PROVIDER='' LINKMIND_ALT_MODEL_ID='' LINKMIND_ALT_MODEL_KEY=''
    export SPRING_DATASOURCE_URL="$account_url" LINKMIND_INITIAL_ADMIN_PASSWORD='' LINKMIND_REPLAY_WECHAT_KEY=''
else
    start fixture python3 scripts/conversation_model_fixture.py --port "$fixture_port"
fi
start "backend-$http_port" env SPRING_PROFILES_ACTIVE="$profile" LINKMIND_HTTP_PORT="$http_port" \
    LINKMIND_WEB_ORIGIN="$LINKMIND_REPLAY_WEB" "$JAVA_HOME/bin/java" -jar "$jar"
export LINKMIND_REPLAY_BACKEND_PID="$last_pid" LINKMIND_REPLAY_BACKEND_JAR="$jar"
export LINKMIND_REPLAY_BACKEND_PORT="$http_port"
if [ "$peer" = true ]; then
    start "backend-$peer_port" env SPRING_PROFILES_ACTIVE=replay LINKMIND_HTTP_PORT="$peer_port" \
        LINKMIND_WEB_ORIGIN="$LINKMIND_REPLAY_WEB" "$JAVA_HOME/bin/java" -jar "$jar"
fi
if [ "$mode" = --text ]; then
    start "backend-$normal_port" env SPRING_PROFILES_ACTIVE=default LINKMIND_HTTP_PORT="$normal_port" \
        LINKMIND_WEB_ORIGIN="$LINKMIND_NORMAL_WEB" LINKMIND_MODEL_ID=replay-normal \
        OPENAI_API_KEY='' DEEPSEEK_API_KEY='' \
        SPRING_DATASOURCE_URL="$account_url" LINKMIND_INITIAL_ADMIN_PASSWORD="$LINKMIND_REPLAY_PASSWORD_B" LINKMIND_REPLAY_WECHAT_KEY='' \
        LINKMIND_ALT_MODEL_URL='' LINKMIND_ALT_MODEL_PROVIDER='' LINKMIND_ALT_MODEL_ID='' LINKMIND_ALT_MODEL_KEY='' \
        "$JAVA_HOME/bin/java" -jar "$jar"
fi
cd frontend
start "web-$web_port" env LINKMIND_HTTP_PORT="$http_port" node node_modules/vite/bin/vite.js --port "$web_port"
if [ "$mode" = --text ]; then
    start "web-$normal_web_port" env LINKMIND_HTTP_PORT="$normal_port" node node_modules/vite/bin/vite.js --port "$normal_web_port"
fi
cd "$root"

printf 'Replay logs and screenshots are in %s\n' "$logs"
checks="$web_port"
if [ "$peer" = true ]; then checks="$checks $peer_port"; fi
if [ "$mode" = --text ]; then checks="$checks $normal_web_port"; fi
for port in $checks; do
    attempts=0
    until curl --noproxy '*' --silent --fail --max-time 1 "http://127.0.0.1:$port/api/health" > /dev/null; do
        attempts=$((attempts + 1))
        if [ "$attempts" -ge 50 ]; then
            printf 'Health check failed on port %s. Check the replay logs.\n' "$port" >&2
            exit 1
        fi
        sleep 0.4
    done
done
for pid in $pids; do
    if ! kill -0 "$pid" 2>/dev/null; then
        printf 'A replay process exited during startup. Check the replay logs and port availability.\n' >&2
        exit 1
    fi
done
case "$mode" in
    --runtime|--compact-live) node scripts/replay-runtime.mjs "$mode" ;;
    --inflight|--inflight-live) node scripts/replay-inflight.mjs "$mode" ;;
    --delivery|--delivery-live) node scripts/replay-delivery.mjs "$mode" ;;
    --text) node scripts/replay-conversations.mjs ;;
    --web-live) node scripts/replay-web-search.mjs ;;
    --catalog) node scripts/replay-model-catalog.mjs ;;
    *) node scripts/replay-model-tools.mjs "$mode" ;;
esac
