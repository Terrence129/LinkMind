#!/bin/bash
# Disposable schema in linkmind_demo, never a real model or a WeChat instance.
set -eu
cd "$(dirname "$0")/../.."
for flag in "$@"; do
    case "$flag" in --flash|--terra) exit 2;; esac
done
schema="wx_$(uuidgen | tr 'A-Z' 'a-z' | tr -d '-')"
export PGHOST=127.0.0.1 PGPORT=5432 PGDATABASE=linkmind_demo PGOPTIONS='-c client_min_messages=warning'
psql -Xw -v ON_ERROR_STOP=1 -c "CREATE SCHEMA $schema"
trap 'psql -Xw -v ON_ERROR_STOP=1 -c "DROP SCHEMA $schema CASCADE"' EXIT
export SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:5432/linkmind_demo?currentSchema=$schema,public"
export LINKMIND_TEST_SCHEMA="$schema"
python3 scripts/replay-wechat.py "$@"
