#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# 一条命令在本机跑起最小开发栈：PostgreSQL（Docker）+ 后端（dev profile，模拟 AI）+ H5 前端，
# 灌入演示项目并打开浏览器。不需要任何 AI Key，也不起 OCR / ASR / PPT 等旁路服务。
# Ctrl-C、任一步失败或脚本退出时，停掉本次启动的进程树与本次启动的数据库容器（数据卷保留；运行前已在跑的容器不动）。
#
# 可选环境变量：
#   AI_MOCK_ENABLED=false   改用真实模型（需自行在设置页配置供应商）
#   AWD_SKIP_BUILD=1        跳过后端 mvn package（jar 已是最新时省时间）
#   AWD_NO_OPEN=1           不自动打开浏览器
#   AWD_DB_PORT=55432       Postgres 宿主端口
#   AWD_DB_MIRROR=<仓库>    Docker Hub 拉不到数据库镜像时改用的镜像站仓库（按固定 digest 拉取）；设为空则不回退
set -euo pipefail
umask 077
START_SECONDS=$SECONDS

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DATA="$ROOT/.quickstart"
BACKEND_PORT=9696   # 前端本地开发固定连 9696（frontend/src/services/api.js）
WEB_PORT=5173
export AWD_DB_PORT="${AWD_DB_PORT:-55432}"
export AWD_QUICKSTART_STATE="$DATA"

say() { printf '\n== %s\n' "$*"; }
die() { printf '\n✗ %s\n' "$*" >&2; exit 1; }

# ---- 1. 前置检查 ----
say "检查依赖"
command -v docker >/dev/null || die "未找到 docker。请安装 Docker Desktop（或 Docker Engine + compose 插件）"
docker info >/dev/null 2>&1 || die "Docker 没在运行，先启动 Docker"
docker compose version >/dev/null 2>&1 || die "需要 docker compose v2（docker compose 子命令）"
command -v mvn >/dev/null || die "未找到 mvn。请安装 Maven 3.x"
command -v node >/dev/null && command -v npm >/dev/null || die "未找到 node/npm。请安装 Node.js 22+"
NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]')"
[ "$NODE_MAJOR" -ge 22 ] || printf '\n! 建议使用 Node.js 22+（当前 %s），继续运行 / Node.js 22+ is recommended; continuing\n' "$(node -v)"
if [ -x /usr/libexec/java_home ] && /usr/libexec/java_home -v 21 >/dev/null 2>&1; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
fi
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/}java"
JAVA_MAJOR="$("$JAVA" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)"
[ "$JAVA_MAJOR" = "21" ] || die "需要 JDK 21（当前：${JAVA_MAJOR:-未找到}）。可设 JAVA_HOME 指向 JDK 21"
for port in "$BACKEND_PORT" "$WEB_PORT"; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
    die "端口 $port 已被占用（可能是另一份 AWD 后端/前端）。先停掉它再运行"
  fi
done

if [ "${AWD_NO_OPEN:-0}" != "1" ]; then
  node "$ROOT/scripts/quickstart/browser.mjs" --preflight
fi
printf '[quickstart] preflight_seconds=%s\n' "$((SECONDS - START_SECONDS))"

# ---- 退出清理 ----
# 本脚本起的后台进程都记在 PIDS 里。清理时只取其中 bash 作业表里仍在运行的（已退出的不碰，防 PID 被复用），
# 连同它们的子孙（npm 生命周期脚本、Maven 派生的 Java、uni/vite 的子进程）一起 TERM，最多等 5 秒，剩下的 KILL。
# 只按 PID 发信号，不碰调用方终端的进程组。bash 3.2 可用（macOS 自带）。
PIDS=()
DB_STARTED=0
CLEANED=0
COMPOSE_FILE="$ROOT/docker-compose.dev.yml"
forget() {
  local keep=() p
  for p in ${PIDS[@]+"${PIDS[@]}"}; do [ "$p" = "$1" ] || keep+=("$p"); done
  PIDS=(${keep[@]+"${keep[@]}"})
}
tree_pids() {  # 打印给定 PID 及其全部子孙
  [ $# -gt 0 ] || return 0
  ps -A -o pid= -o ppid= | awk -v roots="$*" '
    { kids[$2] = kids[$2] " " $1 }
    END {
      n = split(roots, q, " ")
      for (i = 1; i <= n; i++) {
        if (seen[q[i]]++) continue
        print q[i]
        m = split(kids[q[i]], c, " ")
        for (j = 1; j <= m; j++) q[++n] = c[j]
      }
    }'
}
running_of() {  # 打印其中还在跑的（排除已退出待收的僵尸）
  [ $# -gt 0 ] || return 0
  { ps -o pid= -o stat= -p "$(echo "$@" | tr ' ' ',')" 2>/dev/null || true; } | awk '$2 !~ /^Z/ { print $1 }'
}
owned_roots() {  # PIDS 中仍在运行的作业
  local running p
  running=" $(jobs -rp | tr '\n' ' ') "
  for p in ${PIDS[@]+"${PIDS[@]}"}; do case "$running" in *" $p "*) printf '%s ' "$p" ;; esac; done
  return 0
}
stop_processes() {
  local roots pids left i
  roots="$(owned_roots)"
  [ -n "$roots" ] || { PIDS=(); return 0; }
  pids="$(tree_pids $roots)"
  kill -TERM $pids 2>/dev/null || true
  for i in 1 2 3 4 5 6 7 8 9 10; do
    left="$(running_of $pids $(tree_pids $roots))"
    [ -n "$left" ] || break
    sleep 0.5
  done
  left="$(running_of $pids $(tree_pids $roots))"
  [ -z "$left" ] || kill -KILL $left 2>/dev/null || true
  wait $roots 2>/dev/null || true
  PIDS=()
}
cleanup() {
  [ "$CLEANED" = 1 ] && return 0
  CLEANED=1
  trap '' INT TERM
  set +e   # 清理尽力而为：某一步失败不能让 errexit 中途打断清理
  stop_processes
  if [ "$DB_STARTED" = 1 ]; then
    docker compose -f "$COMPOSE_FILE" down --timeout 5 >/dev/null 2>&1 || true
    printf '\n已停止后端、前端与本次启动的数据库（数据卷保留）/ Stopped the backend, frontend and the database started by this run (volume kept)\n'
  else
    printf '\n已停止后端与前端 / Stopped the backend and frontend\n'
  fi
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

# 前台的长步骤也放到后台再 wait：wait 会被 INT/TERM 立即打断，trap 当场清理退出，不用等命令自己结束
run() {
  "$@" &
  local pid=$! rc=0
  PIDS+=("$pid")
  wait "$pid" || rc=$?
  forget "$pid"
  return $rc
}

# A new named volume isolates this checkout; legacy demo/developer volumes are preserved.
node "$ROOT/scripts/quickstart/auth.mjs" --prepare-database
set -a
source "$DATA/database.env"
source "$DATA/admin.env"
set +a
export COMPOSE_PROJECT_NAME="awd-quickstart-$(node -e 'process.stdout.write(require("crypto").createHash("sha256").update(process.argv[1]).digest("hex").slice(0,12))' "$ROOT")"
# ---- 2. 数据库 ----
printf '[quickstart] database_setup_start_seconds=%s\n' "$((SECONDS - START_SECONDS))"
say "启动 PostgreSQL（127.0.0.1:${AWD_DB_PORT}）"
# 数据库镜像从获取到启动一律按固定 digest 引用（与 docker-compose.dev.yml 的默认值一致），不按 tag 拉取或使用。
# 本机已有的 pgvector/pgvector:pg16 若 digest 不符，按 digest 引用时自然不会被选中。
# 2026-12-26 核对：Docker Hub 官方与 DaoCloud 一致。换 pg16 版本时同步改 docker-compose.dev.yml 与 getting-started。
DB_REPO=pgvector/pgvector
DB_DIGEST=sha256:e6d8e5e37ceb25639628e11ca011b90ff6f2b7beb9c2698b2575f3b0038a4c30
DB_MIRROR="${AWD_DB_MIRROR-m.daocloud.io/docker.io/pgvector/pgvector}"
DB_MIRROR="${DB_MIRROR%%@*}"   # 带了 tag 或 digest 也只取仓库名
case "${DB_MIRROR##*/}" in *:*) DB_MIRROR="${DB_MIRROR%:*}" ;; esac
DB_IMAGE=
for ref in "$DB_REPO@$DB_DIGEST" ${DB_MIRROR:+"$DB_MIRROR@$DB_DIGEST"}; do
  if docker image inspect "$ref" >/dev/null 2>&1; then DB_IMAGE="$ref"; break; fi
done
if [ -z "$DB_IMAGE" ]; then
  if run docker pull "$DB_REPO@$DB_DIGEST"; then
    DB_IMAGE="$DB_REPO@$DB_DIGEST"
  elif [ -n "$DB_MIRROR" ]; then
    # Docker Hub 在部分网络（中国大陆）连不上：改从镜像站按同一 digest 拉取，内容不符 docker 会拒绝
    say "Docker Hub 连不上，改用镜像站 $DB_MIRROR / Docker Hub could not be reached; using the mirror $DB_MIRROR instead"
    run docker pull "$DB_MIRROR@$DB_DIGEST" || die "没能从镜像站拿到指定内容的镜像（${DB_DIGEST}）：镜像站连不上，或它没有与 digest 一致的镜像，原因见上面 docker 的报错。已停止。可用 AWD_DB_MIRROR 换一个镜像站 / The mirror did not provide the image with the pinned digest; stopped."
    DB_IMAGE="$DB_MIRROR@$DB_DIGEST"
  else
    die "没能从 Docker Hub 拉取数据库镜像（${DB_REPO}@${DB_DIGEST}），镜像站回退已关闭（AWD_DB_MIRROR 为空）/ Could not pull the database image and the mirror fallback is disabled"
  fi
fi
export AWD_DB_IMAGE="$DB_IMAGE"
# 运行前已在跑的数据库容器不归本次管，退出时不停它
if [ -z "$(docker compose -f "$COMPOSE_FILE" ps -q --status running postgres 2>/dev/null)" ]; then DB_STARTED=1; fi
run docker compose -f "$COMPOSE_FILE" up -d --wait
printf '[quickstart] database_ready_seconds=%s\n' "$((SECONDS - START_SECONDS))"

# ---- 3. 后端 ----
# 前端依赖与后端构建同时下载。以 npm 装完才写的 .package-lock.json 判断是否装好，中断过的安装会重装
NPM_PID=
if [ ! -f "$ROOT/frontend/node_modules/.package-lock.json" ]; then
  say "安装前端依赖（npm ci，与后端构建同时进行，日志 .quickstart/npm-ci.log）"
  (cd "$ROOT/frontend" && exec npm ci --no-audit --no-fund) > "$DATA/npm-ci.log" 2>&1 &
  NPM_PID=$!
  PIDS+=("$NPM_PID")
fi

# npm ci 一旦失败就当场停下，不陪着 Maven 跑完（bash 3.2 没有 wait -n，只能轮询）
check_npm() {
  [ -n "$NPM_PID" ] && ! kill -0 "$NPM_PID" 2>/dev/null || return 0
  local rc=0
  wait "$NPM_PID" || rc=$?
  forget "$NPM_PID"
  NPM_PID=
  [ "$rc" = 0 ] || { tail -30 "$DATA/npm-ci.log"; die "前端依赖安装失败，见 .quickstart/npm-ci.log / npm ci failed; see .quickstart/npm-ci.log"; }
}
run_mvn() {
  mvn "$@" &
  local pid=$! rc=0
  PIDS+=("$pid")
  while kill -0 "$pid" 2>/dev/null; do check_npm; sleep 1; done
  wait "$pid" || rc=$?
  forget "$pid"
  return $rc
}

cd "$ROOT/backend"
if [ "${AWD_SKIP_BUILD:-0}" != "1" ] || ! ls target/backend-*.jar >/dev/null 2>&1; then
  say "构建后端（首次需要下载依赖，可能要几分钟）"
  # 只下载本机平台的 ffmpeg 原生库；认不出的平台仍按 pom 默认取全平台
  case "$(uname -s)-$(uname -m)" in
    Darwin-arm64) PLATFORM=macosx-arm64 ;;
    Darwin-x86_64) PLATFORM=macosx-x86_64 ;;
    Linux-x86_64) PLATFORM=linux-x86_64 ;;
    Linux-aarch64) PLATFORM=linux-arm64 ;;
    *) PLATFORM= ;;
  esac
  run_mvn -q -B -f plugin-api/pom.xml -DskipTests install
  run_mvn -q -B -DskipTests ${PLATFORM:+-Djavacpp.platform=$PLATFORM} package
fi
JAR="$(ls target/backend-*.jar | head -1)"

printf '[quickstart] build_seconds=%s\n' "$((SECONDS - START_SECONDS))"

say "启动后端（dev profile，日志 .quickstart/backend.log）"
# user.home、存储、已装插件目录都指到 .quickstart/：不碰本机桌面版的 ~/.aiworkdeck，也不往源码树里写
SPRING_PROFILES_ACTIVE=dev \
STORAGE_LOCAL_ROOT_PATH="$DATA/storage" \
AI_PLUGINS_DIR="$DATA/plugins" \
AI_SKILLS_BUILTIN_DIR="$ROOT/backend/skills" \
AI_PLUGINS_BUNDLED_DIR="$ROOT/official-plugins" \
  "$JAVA" -Duser.home="$DATA/home" -jar "$JAR" > "$DATA/backend.log" 2>&1 &
BACKEND_PID=$!
PIDS+=("$BACKEND_PID")
for i in $(seq 1 120); do
  curl -sf --max-time 5 "http://127.0.0.1:$BACKEND_PORT/api/site" >/dev/null 2>&1 && break
  kill -0 "$BACKEND_PID" 2>/dev/null || { tail -30 "$DATA/backend.log"; die "后端启动失败，见 .quickstart/backend.log"; }
  [ "$i" = 120 ] && die "后端 240 秒内未就绪，见 .quickstart/backend.log"
  check_npm
  sleep 2
done

# 先等前端依赖装完并确认成功，再改演示数据：npm 失败不会拖到灌完数据才发现
while [ -n "$NPM_PID" ]; do check_npm; sleep 1; done
printf '[quickstart] frontend_dependencies_ready_seconds=%s\n' "$((SECONDS - START_SECONDS))"

say "灌入演示数据"
run node "$ROOT/scripts/quickstart/seed-demo.mjs" "http://127.0.0.1:$BACKEND_PORT" > "$DATA/seed.out"
sed '$d' "$DATA/seed.out"
printf '[quickstart] seed_seconds=%s\n' "$((SECONDS - START_SECONDS))"
DEMO_ID="$(tail -1 "$DATA/seed.out")"

# ---- 4. 前端 ----
cd "$ROOT/frontend"
say "启动前端（日志 .quickstart/frontend.log）"
node node_modules/@dcloudio/vite-plugin-uni/bin/uni.js --port "$WEB_PORT" > "$DATA/frontend.log" 2>&1 &
FRONTEND_PID=$!
PIDS+=("$FRONTEND_PID")
for i in $(seq 1 120); do
  curl -sf --max-time 5 "http://localhost:$WEB_PORT/" >/dev/null 2>&1 && break
  kill -0 "$FRONTEND_PID" 2>/dev/null || { tail -30 "$DATA/frontend.log"; die "前端启动失败，见 .quickstart/frontend.log"; }
  [ "$i" = 120 ] && die "前端 240 秒内未就绪，见 .quickstart/frontend.log"
  sleep 2
done

run node "$ROOT/scripts/quickstart/auth.mjs" --health "http://127.0.0.1:$BACKEND_PORT"
printf '[quickstart] frontend_ready_seconds=%s\n' "$((SECONDS - START_SECONDS))"

# Existing server-mode session, injected through a private pipe into an owned browser profile.
URL="http://localhost:$WEB_PORT/#/pages/project-overview/project-overview?id=$DEMO_ID"
if [ "${AWD_NO_OPEN:-0}" != "1" ]; then
  node "$ROOT/scripts/quickstart/browser.mjs" "$URL" &
  BROWSER_PID=$!
  PIDS+=("$BROWSER_PID")
  if [ "${AWD_ACCEPTANCE:-0}" = "1" ]; then
    wait "$BROWSER_PID"
    printf '[quickstart] total_seconds=%s\n' "$((SECONDS - START_SECONDS))"
    exit 0
  fi
fi
printf '\n✓ AI WorkDeck 已就绪：%s\n  AI：%s\n  按 Ctrl-C 停止\n' "$URL" \
  "$([ "${AI_MOCK_ENABLED:-true}" = "false" ] && echo '真实模型（需在设置页配置）' || echo '模拟 AI（无需 Key）')"
if [ -n "${BROWSER_PID:-}" ]; then wait "$BROWSER_PID"; else wait; fi
