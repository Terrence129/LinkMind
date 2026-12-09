#!/bin/sh
# Launch isolated loopback processes, while keeping acceptance data in linkmind_demo.
set -eu
cd "$(dirname "$0")/.."
root=$(pwd)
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
export LINKMIND_REPLAY_WEB=http://127.0.0.1:5173
export LINKMIND_REPLAY_PEER_HTTP=http://127.0.0.1:8082
export LINKMIND_NORMAL_WEB=http://127.0.0.1:5174
export LINKMIND_REPLAY_FIXTURE=http://127.0.0.1:9091
export LINKMIND_REPLAY_ARTIFACTS="${LINKMIND_REPLAY_ARTIFACTS:-$logs/browser}"

if ! psql -X -w -h 127.0.0.1 -p "${LINKMIND_DB_PORT:-5432}" \
        -U "${LINKMIND_DB_USER:-$(id -un)}" -d linkmind_demo -c 'SELECT 1;' > "$logs/database.log" 2>&1; then
    printf 'Cannot connect to linkmind_demo. See %s/database.log\n' "$logs" >&2
    exit 1
fi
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
export LINKMIND_MODEL_PROVIDER=fixture
export LINKMIND_MODEL_KEY="$LINKMIND_REPLAY_CONTROL_KEY"
export LINKMIND_STREAM_IDLE_SECONDS=18

start fixture python3 scripts/conversation_model_fixture.py
for port in 8080 8082; do
    start "backend-$port" env SPRING_PROFILES_ACTIVE=replay LINKMIND_HTTP_PORT="$port" \
        LINKMIND_WEB_ORIGIN="$LINKMIND_REPLAY_WEB" LINKMIND_MODEL_ID=replay-alpha \
        LINKMIND_ALT_MODEL_URL="$LINKMIND_MODEL_URL" LINKMIND_ALT_MODEL_PROVIDER=fixture \
        LINKMIND_ALT_MODEL_ID=replay-beta LINKMIND_ALT_MODEL_KEY="$LINKMIND_MODEL_KEY" \
        "$JAVA_HOME/bin/java" -jar "$jar"
done
start backend-8083 env SPRING_PROFILES_ACTIVE=default LINKMIND_HTTP_PORT=8083 \
    LINKMIND_WEB_ORIGIN="$LINKMIND_NORMAL_WEB" LINKMIND_MODEL_ID=replay-normal \
    LINKMIND_LOCAL_PASSWORD= LINKMIND_LOCAL_QUICK_LOGIN=auto \
    LINKMIND_ALT_MODEL_URL='' LINKMIND_ALT_MODEL_PROVIDER='' LINKMIND_ALT_MODEL_ID='' LINKMIND_ALT_MODEL_KEY='' \
    "$JAVA_HOME/bin/java" -jar "$jar"
cd frontend
start web-5173 env LINKMIND_HTTP_PORT=8080 node node_modules/vite/bin/vite.js --port 5173
start web-5174 env LINKMIND_HTTP_PORT=8083 node node_modules/vite/bin/vite.js --port 5174
cd "$root"

printf 'Replay logs and screenshots are in %s\n' "$logs"
for port in 5173 5174 8082; do
    attempts=0
    until curl --noproxy '*' --silent --fail --max-time 1 "http://127.0.0.1:$port/api/health" > /dev/null; do
        attempts=$((attempts + 1))
        if [ "$attempts" -ge 30 ]; then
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
node scripts/replay-conversations.mjs
