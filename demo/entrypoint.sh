#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# Starts the demo: backend (H2, no PostgreSQL) -> seed the demo project -> web server.
# Runs inside the container (demo/Dockerfile) and on the host (demo/run.sh); both set the AWD_DEMO_* paths.
#
#   AWD_DEMO_JAR       backend jar                      AWD_DEMO_WEB       built workbench (build-web.sh: <out>/web)
#   AWD_DEMO_PLUGINS   bundled plugins dir              AWD_DEMO_SKILLS    backend/skills dir
#   AWD_DEMO_DATA      writable data dir (H2, files, logs)
#   DEMO_LANG          seed language: en (default) or zh
#   PORT               public port (default 8080)       OPENROUTER_API_KEY + AI_MOCK_ENABLED=false  optional live AI
set -euo pipefail
printf 'The anonymous Docker demo is retired. Use ./scripts/quickstart.sh from the source checkout; existing demo data is preserved.\n' >&2
exit 1
HERE="$(cd "$(dirname "$0")" && pwd)"
: "${AWD_DEMO_JAR:?}" "${AWD_DEMO_WEB:?}" "${AWD_DEMO_PLUGINS:?}" "${AWD_DEMO_SKILLS:?}" "${AWD_DEMO_DATA:?}"
PORT="${PORT:-8080}"
BACKEND_PORT="${AWD_DEMO_BACKEND_PORT:-19696}"
mkdir -p "$AWD_DEMO_DATA/home" "$AWD_DEMO_DATA/storage" "$AWD_DEMO_DATA/plugins"
READY="$AWD_DEMO_DATA/ready"
rm -f "$READY"

PIDS=()
cleanup() { trap - INT TERM EXIT; [ ${#PIDS[@]} -gt 0 ] && kill "${PIDS[@]}" 2>/dev/null || true; wait 2>/dev/null || true; }
trap cleanup INT TERM EXIT

# The H2 URL mirrors application-desktop.yml (a bare URL fails on the reserved word VALUE).
# `dev` is the only profile that may enable the mock AI; it also forces local mode on 127.0.0.1.
export SPRING_PROFILES_ACTIVE=dev
export SPRING_DATASOURCE_URL="jdbc:h2:file:$AWD_DEMO_DATA/home/awd;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;AUTO_SERVER=TRUE;OPTIMIZE_REUSE_RESULTS=FALSE"
export SPRING_DATASOURCE_DRIVER_CLASS_NAME=org.h2.Driver
export SPRING_DATASOURCE_USERNAME=sa
export SPRING_DATASOURCE_PASSWORD=
export SPRING_JPA_DATABASE_PLATFORM=org.hibernate.dialect.H2Dialect
export SERVER_PORT="$BACKEND_PORT"
export STORAGE_LOCAL_ROOT_PATH="$AWD_DEMO_DATA/storage"
export AI_PLUGINS_DIR="$AWD_DEMO_DATA/plugins"
export AI_SKILLS_BUILTIN_DIR="$AWD_DEMO_SKILLS"
export AI_PLUGINS_BUNDLED_DIR="$AWD_DEMO_PLUGINS"
export AI_MOCK_ENABLED="${AI_MOCK_ENABLED:-true}"
export AWD_DISABLE_UPDATES=1

echo "[demo] starting backend (log: $AWD_DEMO_DATA/backend.log)"
java -Xmx1g -Duser.home="$AWD_DEMO_DATA/home" -jar "$AWD_DEMO_JAR" > "$AWD_DEMO_DATA/backend.log" 2>&1 &
BACKEND_PID=$!
PIDS+=("$BACKEND_PID")

# Serve right away so the port answers; /healthz stays 503 until the seed is done.
PORT="$PORT" API_BASE="http://127.0.0.1:$BACKEND_PORT" WEB_ROOT="$AWD_DEMO_WEB" READY_FILE="$READY" node "$HERE/serve.mjs" &
PIDS+=("$!")

for i in $(seq 1 150); do
  curl -sf "http://127.0.0.1:$BACKEND_PORT/api/admin/wizard" >/dev/null 2>&1 && break
  kill -0 "$BACKEND_PID" 2>/dev/null || { tail -40 "$AWD_DEMO_DATA/backend.log"; echo "[demo] backend exited" >&2; exit 1; }
  [ "$i" = 150 ] && { tail -40 "$AWD_DEMO_DATA/backend.log"; echo "[demo] backend not ready after 300 s" >&2; exit 1; }
  sleep 2
done

echo "[demo] seeding the demo project"
SEED_OUT="$(node "$HERE/seed.mjs" "http://127.0.0.1:$BACKEND_PORT")"
printf '%s\n' "$SEED_OUT" | sed '$d'
PROJECT_ID="$(printf '%s\n' "$SEED_OUT" | tail -1)"
echo "$PROJECT_ID" > "$READY"

echo
echo "AI WorkDeck demo is ready:"
echo "  http://localhost:$PORT/#/pages/project-overview/project-overview?id=$PROJECT_ID"
echo "  AI: $([ "$AI_MOCK_ENABLED" = "false" ] && echo 'your own model key' || echo 'pre-baked offline demo (no key)')"
wait "$BACKEND_PID"
