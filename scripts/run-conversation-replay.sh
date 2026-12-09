#!/bin/sh
# Run with isolated loopback processes. Test records are kept in linkmind_demo.
set -eu
cd "$(dirname "$0")/.."
root=$(pwd)
mode=${1:---text}
case "$mode" in
    --text|--tools|--live|--catalog) ;;
    *) printf 'Usage: %s [--text|--tools|--live|--catalog]\n' "$0" >&2; exit 2 ;;
esac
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
cleanup() {
    for pid in $pids; do
        kill -TERM "$pid" 2>/dev/null || true
    done
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

: "${JAVA_HOME:=$(/usr/libexec/java_home -v 21)}"
export JAVA_HOME
export LINKMIND_DB_NAME=linkmind_demo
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
ports="$web_port $http_port"
if [ "$mode" != --catalog ]; then ports="$ports $fixture_port"; fi
if [ "$mode" = --text ]; then ports="$ports $normal_web_port $peer_port $normal_port"; fi
if [ "$mode" = --tools ]; then ports="$ports $peer_port"; fi
for port in $ports; do
    if lsof -ti "TCP:$port" -sTCP:LISTEN >/dev/null 2>&1; then
        printf 'Port %s is already in use. Set the corresponding LINKMIND_REPLAY_*_PORT.\n' "$port" >&2
        exit 1
    fi
done
(cd backend && ./mvnw verify) > "$logs/build.log" 2>&1 || {
    cat "$logs/build.log" >&2
    exit 1
}
if [ ! -f frontend/node_modules/vite/bin/vite.js ]; then
    printf 'Install frontend dependencies with (cd frontend && npm ci).\n' >&2
    exit 1
fi

start() {
    label=$1
    shift
    "$@" > "$logs/$label.log" 2>&1 &
    pids="$pids $!"
}

jar="$root/backend/target/linkmind-backend-0.0.1-SNAPSHOT.jar"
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
if [ "$mode" = --tools ] || [ "$mode" = --live ]; then
    export LINKMIND_TOOL_FIXTURE_ORIGIN="$LINKMIND_REPLAY_FIXTURE"
    export LINKMIND_MODEL_PROTOCOL=openai-responses
    export LINKMIND_MODEL_URL="$LINKMIND_REPLAY_FIXTURE/v1/responses"
    export LINKMIND_MODEL_PROVIDER=OpenAI
    export LINKMIND_ALT_MODEL_PROVIDER=DeepSeek
    export LINKMIND_ALT_MODEL_PROTOCOL=deepseek-chat
    export LINKMIND_MAX_STEPS=8
    export LINKMIND_TURN_TIMEOUT_SECONDS=12
fi
if [ "$mode" = --live ]; then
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

if [ "$mode" = --catalog ]; then
    profile=default
    export LINKMIND_MODEL_URL='' LINKMIND_MODEL_PROVIDER='' LINKMIND_MODEL_ID='' LINKMIND_MODEL_KEY=''
    export LINKMIND_ALT_MODEL_URL='' LINKMIND_ALT_MODEL_PROVIDER='' LINKMIND_ALT_MODEL_ID='' LINKMIND_ALT_MODEL_KEY=''
    export LINKMIND_LOCAL_QUICK_LOGIN=auto LINKMIND_LOCAL_PASSWORD=''
else
    start fixture python3 scripts/conversation_model_fixture.py --port "$fixture_port"
fi
start "backend-$http_port" env SPRING_PROFILES_ACTIVE="$profile" LINKMIND_HTTP_PORT="$http_port" \
    LINKMIND_WEB_ORIGIN="$LINKMIND_REPLAY_WEB" "$JAVA_HOME/bin/java" -jar "$jar"
if [ "$mode" = --text ] || [ "$mode" = --tools ]; then
    start "backend-$peer_port" env SPRING_PROFILES_ACTIVE=replay LINKMIND_HTTP_PORT="$peer_port" \
        LINKMIND_WEB_ORIGIN="$LINKMIND_REPLAY_WEB" "$JAVA_HOME/bin/java" -jar "$jar"
fi
if [ "$mode" = --text ]; then
    start "backend-$normal_port" env SPRING_PROFILES_ACTIVE=default LINKMIND_HTTP_PORT="$normal_port" \
        LINKMIND_WEB_ORIGIN="$LINKMIND_NORMAL_WEB" LINKMIND_MODEL_ID=replay-normal \
        OPENAI_API_KEY='' DEEPSEEK_API_KEY='' \
        LINKMIND_LOCAL_PASSWORD= LINKMIND_LOCAL_QUICK_LOGIN=auto \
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
if [ "$mode" = --text ] || [ "$mode" = --tools ]; then checks="$checks $peer_port"; fi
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
    --text) node scripts/replay-conversations.mjs ;;
    --catalog) node scripts/replay-model-catalog.mjs ;;
    *) node scripts/replay-model-tools.mjs "$mode" ;;
esac
