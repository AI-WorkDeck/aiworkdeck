#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# The 5-minute demo without Docker: builds the backend jar and the browser workbench once, then runs
# demo/entrypoint.sh (H2, seeded demo project, no PostgreSQL, no model key). Needs JDK 21, Maven, Node 20+.
# Everything lives under demo/.run/ (git-ignored); it never touches ~/.aiworkdeck.
#   PORT=8080            public port           AWD_DEMO_REBUILD=1   force a rebuild
#   AWD_NO_OPEN=1        do not open a browser
#   DEMO_MIRROR=cn       Maven and npm downloads through mainland mirrors (Aliyun, npmmirror)
set -euo pipefail
printf 'The anonymous Docker demo is retired. Use ./scripts/quickstart.sh from the source checkout; existing demo data is preserved.\n' >&2
exit 1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
RUN="$ROOT/demo/.run"
export PORT="${PORT:-8080}"
die() { printf '\n✗ %s\n' "$*" >&2; exit 1; }

command -v mvn >/dev/null || die "Maven 3 not found"
command -v node >/dev/null && command -v npm >/dev/null || die "Node.js 20+ not found"
command -v curl >/dev/null || die "curl not found"
if [ -x /usr/libexec/java_home ] && /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21)"; export PATH="$JAVA_HOME/bin:$PATH"
fi
JAVA_MAJOR="$(java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)"
[ "$JAVA_MAJOR" = "21" ] || die "JDK 21 required (found: ${JAVA_MAJOR:-none}); set JAVA_HOME"
if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; then die "port $PORT is in use; try PORT=8081 ./demo/run.sh"; fi

MVN_SETTINGS=()
if [ "${DEMO_MIRROR:-}" = cn ]; then
  MVN_SETTINGS=(-s "$ROOT/demo/tools/maven-cn.xml"); export npm_config_registry=https://registry.npmmirror.com/
fi
mkdir -p "$RUN"
if [ "${AWD_DEMO_REBUILD:-0}" = 1 ] || [ ! -f "$RUN/out/web/index.html" ]; then
  echo "== building the workbench and editor engine (first run only)"
  "$ROOT/demo/tools/build-web.sh" "$RUN/out"
fi
if [ "${AWD_DEMO_REBUILD:-0}" = 1 ] || [ ! -f "$RUN/backend.jar" ]; then
  echo "== building the backend (first run only)"
  mvn -B -q ${MVN_SETTINGS[@]+"${MVN_SETTINGS[@]}"} -f "$ROOT/backend/plugin-api/pom.xml" install -DskipTests
  mvn -B -q ${MVN_SETTINGS[@]+"${MVN_SETTINGS[@]}"} -f "$ROOT/backend/pom.xml" -DskipTests package
  cp "$ROOT"/backend/target/backend-*.jar "$RUN/backend.jar"
fi

export AWD_DEMO_JAR="$RUN/backend.jar" AWD_DEMO_WEB="$RUN/out/web" AWD_DEMO_PLUGINS="$RUN/out/official-plugins" \
       AWD_DEMO_SKILLS="$ROOT/backend/skills" AWD_DEMO_DATA="$RUN/data"
if [ "${AWD_NO_OPEN:-0}" != 1 ]; then
  ( for _ in $(seq 1 300); do
      if [ -s "$RUN/data/ready" ]; then
        URL="http://localhost:$PORT/#/pages/project-overview/project-overview?id=$(cat "$RUN/data/ready")"
        if command -v open >/dev/null; then open "$URL"; elif command -v xdg-open >/dev/null; then xdg-open "$URL" >/dev/null 2>&1 || true; fi
        break
      fi; sleep 2; done ) &
fi
exec "$ROOT/demo/entrypoint.sh"
