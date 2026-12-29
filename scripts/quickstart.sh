#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# 一条命令在本机跑起最小开发栈：PostgreSQL（Docker）+ 后端（dev profile，模拟 AI）+ H5 前端，
# 灌入演示项目并打开浏览器。不需要任何 AI Key，也不起 OCR / ASR / PPT 等旁路服务。
# Ctrl-C、任一步失败或脚本退出时，停掉本次启动的进程组与本次启动的数据库容器（按容器 ID，数据卷保留；运行前已在跑的容器不动）。
#
# 可选环境变量：
#   AI_MOCK_ENABLED=false   改用真实模型（需自行在设置页配置供应商）
#   AWD_NO_PREBUILT=1       关闭默认预构建后端（排错用，强制现场 Maven 构建）
#   AWD_PREBUILT_FALLBACK=1 预构建获取/校验失败时退回现场构建（默认 1）；设 0 则直接失败
#   AWD_NO_EDITOR=1         关闭默认浏览器文档编辑器安装（排错用，降级为只读预览）
#   AWD_SKIP_BUILD=1        跳过后端构建（target/backend-*.jar 已是最新时省时间）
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

# ---- 进程与退出清理 ----
# 本脚本起的每个后台作业各占一个新的进程组（启动时临时 set -m，组号即作业 PID），组号记进 PGIDS、永不删除：
# 作业的根进程先退出了，它留下的子孙（npm 生命周期脚本、Maven 派生的进程、uni/vite 的子进程）仍在这个组里，照样停得到。
# 清理时只向本次创建、且此刻仍有成员的组发信号：先 TERM，最多等 5 秒，剩下的 KILL。组里还有成员时组号不会被别的进程占用，
# 每次发信号前都重新确认组还在（旧号码被复用的窗口只剩确认与发信号之间的一瞬）；绝不向脚本自己或调用方终端的进程组发信号。
# 自己调 setsid 脱离进程组的守护进程不在此列。
# 前台的长步骤也放进后台作业再 wait：wait 会被 INT/TERM 立即打断，trap 当场清理退出。bash 3.2 可用（macOS 自带）。
PGIDS=()
LAST_PID=
DB_STARTING=0   # 1 = 本次运行前没有在跑的数据库容器，本次执行了 compose up：此后在跑的那个容器归本次管
DB_CID=         # 本次实际启动的数据库容器 ID
CLEANED=0
COMPOSE_FILE="$ROOT/docker-compose.dev.yml"
spawn() {  # 后台起一个作业，独占新进程组；PID（也是组号）放在 LAST_PID
  set -m
  "$@" </dev/null &
  LAST_PID=$!
  set +m
  PGIDS+=("$LAST_PID")
}
live_groups() {  # 本次创建、此刻仍有成员的进程组
  local g mine
  mine="$(ps -o pgid= -p $$ 2>/dev/null | tr -d ' ')"
  for g in ${PGIDS[@]+"${PGIDS[@]}"}; do
    [ "$g" != "$mine" ] && [ "$g" != "$$" ] && kill -0 -- "-$g" 2>/dev/null && printf '%s ' "$g"
  done
  return 0
}
signal_groups() {  # signal_groups 信号 组号...（只用于 live_groups 刚确认过的组）
  local sig=$1 g
  shift
  for g in "$@"; do kill "-$sig" -- "-$g" 2>/dev/null || true; done
}
stop_groups() {  # TERM，最多等 秒数 秒，剩下的 KILL；用法：stop_groups 秒数（停全部）
  local polls=$(($1 * 2)) i left
  left="$(live_groups)"
  [ -n "$left" ] || return 1
  signal_groups TERM $left
  for ((i = 0; i < polls; i++)); do
    left="$(live_groups)"
    [ -n "$left" ] || return 0
    sleep 0.5
  done
  left="$(live_groups)"
  [ -z "$left" ] || signal_groups KILL $left
  return 0
}
stop_job() {  # 只停一个作业所在的组（超时用）
  local saved=("${PGIDS[@]}")
  PGIDS=("$1")
  stop_groups 2 || true
  PGIDS=("${saved[@]}")
}
run() {  # 前台步骤：放进后台作业再 wait
  local rc=0
  spawn "$@"
  wait "$LAST_PID" || rc=$?
  return $rc
}
run_limited() {  # 同 run，但最多等 秒数 秒：超时停掉这个作业，返回 124。用法：run_limited 秒数 命令...
  local polls=$(($1 * 5)) pid rc=0 i=0
  shift
  spawn "$@"
  pid=$LAST_PID
  while kill -0 "$pid" 2>/dev/null; do
    if [ "$i" -ge "$polls" ]; then stop_job "$pid"; return 124; fi
    sleep 0.2
    i=$((i + 1))
  done
  wait "$pid" || rc=$?
  return $rc
}
# 本项目 postgres 服务的容器，每行「ID 是否在跑 镜像ID」；Docker 状态读不出来（出错或超时）返回非零
db_state() {  # 用法：db_state 秒数
  run_limited "$1" docker compose -f "$COMPOSE_FILE" ps -a -q postgres > "$DATA/db.ids" 2>/dev/null || return 1
  if [ ! -s "$DATA/db.ids" ]; then : > "$DATA/db.state"; return 0; fi
  run_limited "$1" docker inspect -f '{{.Id}} {{.State.Running}} {{.Image}}' $(cat "$DATA/db.ids") > "$DATA/db.state" 2>/dev/null
}
stop_database() {  # 只停本次实际启动的那个容器（按 ID），整体不超过 截止秒 ；停没停掉如实说
  local deadline=$1 left how
  how="docker compose -f \"$COMPOSE_FILE\" -p \"${COMPOSE_PROJECT_NAME:-}\" stop postgres"
  if [ -z "$DB_CID" ]; then   # compose up 没走完就中断了：此刻在跑的那个就是本次起的（起之前确认过没有在跑的）
    left=$((deadline - SECONDS)); [ "$left" -ge 1 ] || left=1
    if ! db_state "$left"; then
      printf '\n! 读不出数据库容器的状态，本次启动的数据库容器可能仍在运行。可手动停止：%s / Could not read the database container state; the container started by this run may still be running. Stop it with: %s\n' "$how" "$how" >&2
      return 0
    fi
    DB_CID="$(awk '$2 == "true" { print $1; exit }' "$DATA/db.state")"
    [ -n "$DB_CID" ] || return 0   # 没有在跑的，无需停
  fi
  how="docker stop $DB_CID"
  left=$((deadline - SECONDS)); [ "$left" -ge 1 ] || left=1
  if run_limited "$left" docker stop -t 5 "$DB_CID" >/dev/null 2>&1; then
    printf '\n已停止本次启动的数据库容器 %.12s（数据卷保留）/ Stopped the database container started by this run (volume kept)\n' "$DB_CID" >&2
  else
    printf '\n! 没能在时限内停掉本次启动的数据库容器 %.12s，它可能仍在运行。可手动停止：%s / Could not stop the database container in time; it may still be running. Stop it with: %s\n' "$DB_CID" "$how" "$how" >&2
  fi
}
cleanup() {
  [ "$CLEANED" = 1 ] && return 0
  CLEANED=1
  trap '' INT TERM
  set +e   # 清理尽力而为：某一步失败不能让 errexit 中途打断清理
  local deadline=$((SECONDS + 25))   # 进程最多 5 秒多一点，数据库容器用剩下的时间
  if stop_groups 5; then
    printf '\n已停止本次启动的进程 / Stopped the processes started by this run\n' >&2
  fi
  if [ "$DB_STARTING" = 1 ]; then stop_database "$deadline"; fi
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM

# ---- 1. 前置检查 ----
say "检查依赖"
PREBUILT_ENABLED=1
if [ "${AWD_NO_PREBUILT:-0}" = "1" ] || [ "${AWD_PREBUILT_BACKEND:-1}" = "0" ]; then
  PREBUILT_ENABLED=0
fi
PREBUILT_FALLBACK="${AWD_PREBUILT_FALLBACK:-1}"
PREBUILT_HAS_SOURCE=0
if [ "$PREBUILT_ENABLED" = "1" ] && { [ -f "$ROOT/scripts/quickstart/prebuilt-backend.manifest.json" ] || [ -n "${AWD_PREBUILT_BACKEND_JAR:-}" ] || [ -n "${AWD_PREBUILT_BACKEND_URL:-}" ] || [ -n "${AWD_PREBUILT_BACKEND_MANIFEST:-}" ]; }; then
  PREBUILT_HAS_SOURCE=1
fi
command -v docker >/dev/null || die "未找到 docker。请安装 Docker Desktop（或 Docker Engine + compose 插件）"
run_limited 30 docker info >/dev/null 2>&1 || die "Docker 没在运行（或 30 秒内没有响应），先启动 Docker"
run_limited 30 docker compose version >/dev/null 2>&1 || die "需要 docker compose v2（docker compose 子命令）"
if [ "$PREBUILT_HAS_SOURCE" != "1" ]; then
  command -v mvn >/dev/null || die "未找到 mvn。请安装 Maven 3.x"
fi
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
# 数据库镜像从获取到启动一律按固定 digest 引用（docker-compose.dev.yml 里写死同一个 digest），不按 tag 拉取或使用。
# 本机已有的 pgvector/pgvector:pg16 若 digest 不符，按 digest 引用时自然不会被选中。
# 2026-12-26 核对：Docker Hub 官方与 DaoCloud 一致。换 pg16 版本时同步改 docker-compose.dev.yml 与 getting-started。
DB_REPO=pgvector/pgvector
DB_DIGEST=sha256:e6d8e5e37ceb25639628e11ca011b90ff6f2b7beb9c2698b2575f3b0038a4c30
DB_MIRROR="${AWD_DB_MIRROR-m.daocloud.io/docker.io/pgvector/pgvector}"
DB_MIRROR="${DB_MIRROR%%@*}"   # 带了 tag 或 digest 也只取仓库名
case "${DB_MIRROR##*/}" in *:*) DB_MIRROR="${DB_MIRROR%:*}" ;; esac
DB_IMAGE=
for ref in "$DB_REPO@$DB_DIGEST" ${DB_MIRROR:+"$DB_MIRROR@$DB_DIGEST"}; do
  if run_limited 30 docker image inspect "$ref" >/dev/null 2>&1; then DB_IMAGE="$ref"; break; fi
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
# compose 的镜像引用里 digest 是写死的，这里只传仓库名（Docker Hub 或镜像站）
export AWD_DB_REPO="${DB_IMAGE%@*}"
# 运行前已在跑的数据库容器不归本次管：不 compose up（免得 compose 为套用新配置重建它），不停它。
# Docker 状态读不出来时不猜：当它不归本次管，停下，不改动任何容器。
db_state 30 || die "读不出本项目数据库容器的状态（docker compose ps / docker inspect 出错或 30 秒无响应）。为免误动已有的数据库，已停止，没有改动任何容器 / Could not read the database container state; stopped without touching any container"
RUNNING_DB="$(awk '$2 == "true" { print $1 " " $3 }' "$DATA/db.state")"
if [ -n "$RUNNING_DB" ]; then
  run_limited 30 docker image inspect -f '{{.Id}}' "$DB_IMAGE" > "$DATA/db.image" 2>/dev/null || die "读不出数据库镜像 ${DB_IMAGE} 的 ID，已停止，没有改动任何容器 / Could not read the database image ID; stopped without touching any container"
  if [ "$(printf '%s\n' "$RUNNING_DB" | wc -l | tr -d ' ')" = 1 ] && [ "${RUNNING_DB#* }" = "$(cat "$DATA/db.image")" ]; then
    say "数据库容器已在运行（${RUNNING_DB%% *}），镜像与固定 digest 一致，直接复用；退出时不停它"
  else
    die "已有数据库容器在运行（${RUNNING_DB%% *}），但它用的不是固定 digest 的镜像（${DB_REPO}@${DB_DIGEST}）。本脚本不改动它。请先自行停止（数据卷保留）：docker stop ${RUNNING_DB%% *}，再重新运行 / A database container is already running with a different image; it was left untouched. Stop it yourself with: docker stop ${RUNNING_DB%% *}"
  fi
else
  DB_STARTING=1
  run docker compose -f "$COMPOSE_FILE" up -d --wait
  db_state 30 && DB_CID="$(awk '$2 == "true" { print $1; exit }' "$DATA/db.state")"
  [ -n "$DB_CID" ] || die "数据库容器启动后读不出它的 ID，已停止 / Could not read the ID of the database container just started; stopped"
fi
printf '[quickstart] database_ready_seconds=%s\n' "$((SECONDS - START_SECONDS))"

# ---- 3. 后端 ----
# 前端依赖与后端构建同时下载。以 npm 装完才写的 .package-lock.json 判断是否装好，中断过的安装会重装
NPM_PID=
if [ ! -f "$ROOT/frontend/node_modules/.package-lock.json" ]; then
  say "安装前端依赖（npm ci，与后端构建同时进行，日志 .quickstart/npm-ci.log）"
  npm_install() { cd "$ROOT/frontend" && exec npm ci --no-audit --no-fund; }
  spawn npm_install > "$DATA/npm-ci.log" 2>&1
  NPM_PID=$LAST_PID
fi

# npm ci 一旦失败就当场停下，不陪着 Maven 跑完（bash 3.2 没有 wait -n，只能轮询）
check_npm() {
  [ -n "$NPM_PID" ] && ! kill -0 "$NPM_PID" 2>/dev/null || return 0
  local rc=0
  wait "$NPM_PID" || rc=$?
  NPM_PID=
  [ "$rc" = 0 ] || { tail -30 "$DATA/npm-ci.log"; die "前端依赖安装失败，见 .quickstart/npm-ci.log / npm ci failed; see .quickstart/npm-ci.log"; }
}
run_with_npm_watch() {
  local pid rc=0
  spawn "$@"
  pid=$LAST_PID
  while kill -0 "$pid" 2>/dev/null; do check_npm; sleep 1; done
  wait "$pid" || rc=$?
  return $rc
}
run_mvn() { run_with_npm_watch mvn "$@"; }

cd "$ROOT/backend"
JAR=
BACKEND_MODE=
if [ "${AWD_SKIP_BUILD:-0}" = "1" ] && ls target/backend-*.jar >/dev/null 2>&1; then
  JAR="$(ls target/backend-*.jar | head -1)"
  BACKEND_MODE="skipped"
elif [ "$PREBUILT_ENABLED" = "1" ]; then
  PREBUILT_START=$SECONDS
  PREBUILT_RC=0
  run_with_npm_watch node "$ROOT/scripts/quickstart/prebuilt-backend.mjs" > "$DATA/prebuilt-backend.out" || PREBUILT_RC=$?
  if [ "$PREBUILT_RC" = "0" ] && [ -s "$DATA/prebuilt-backend.out" ]; then
    printf '[quickstart] prebuilt_backend_seconds=%s\n' "$((SECONDS - PREBUILT_START))"
    JAR="$(tail -1 "$DATA/prebuilt-backend.out")"
    BACKEND_MODE="prebuilt"
  elif [ "$PREBUILT_RC" = "10" ]; then
    BACKEND_MODE="build"
  elif [ "$PREBUILT_FALLBACK" = "0" ]; then
    printf '[quickstart] prebuilt_backend_seconds=%s\n' "$((SECONDS - PREBUILT_START))"
    die "预构建后端获取或校验失败，且已关闭回退（AWD_PREBUILT_FALLBACK=0）/ Prebuilt backend failed and fallback is disabled"
  else
    printf '[quickstart] prebuilt_backend_seconds=%s\n' "$((SECONDS - PREBUILT_START))"
    printf '\n! 预构建后端获取或校验失败，退回本地 Maven 构建 / Prebuilt backend failed; falling back to local Maven build\n' >&2
    BACKEND_MODE="fallback-build"
  fi
fi

if [ -z "$JAR" ]; then
  command -v mvn >/dev/null || die "未找到 mvn，无法回退到本地构建。请安装 Maven 3.x / mvn not found for fallback build"
  [ -n "$BACKEND_MODE" ] || BACKEND_MODE="build"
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
  JAR="$(ls target/backend-*.jar | head -1)"
fi

printf '[quickstart] backend_mode=%s\n' "$BACKEND_MODE"
printf '[quickstart] build_seconds=%s\n' "$((SECONDS - START_SECONDS))"

say "启动后端（dev profile，日志 .quickstart/backend.log）"
# user.home、存储、已装插件目录都指到 .quickstart/：不碰本机桌面版的 ~/.aiworkdeck，也不往源码树里写
spawn env SPRING_PROFILES_ACTIVE=dev \
  STORAGE_LOCAL_ROOT_PATH="$DATA/storage" \
  AI_PLUGINS_DIR="$DATA/plugins" \
  AI_SKILLS_BUILTIN_DIR="$ROOT/backend/skills" \
  AI_PLUGINS_BUNDLED_DIR="$ROOT/official-plugins" \
  "$JAVA" -Duser.home="$DATA/home" -jar "$JAR" > "$DATA/backend.log" 2>&1
BACKEND_PID=$LAST_PID
backend_alive() { kill -0 "$BACKEND_PID" 2>/dev/null || { tail -30 "$DATA/backend.log"; die "后端启动失败或已退出，见 .quickstart/backend.log / The backend failed or exited; see .quickstart/backend.log"; }; }
for i in $(seq 1 120); do
  curl -sf --max-time 5 "http://127.0.0.1:$BACKEND_PORT/api/site" >/dev/null 2>&1 && break
  backend_alive
  [ "$i" = 120 ] && die "后端 240 秒内未就绪，见 .quickstart/backend.log"
  check_npm
  sleep 2
done

# 先等前端依赖装完并确认成功，再改演示数据：npm 失败不会拖到灌完数据才发现。等的时候也盯着后端，它退出了当场停
while [ -n "$NPM_PID" ]; do backend_alive; check_npm; sleep 1; done
printf '[quickstart] frontend_dependencies_ready_seconds=%s\n' "$((SECONDS - START_SECONDS))"

say "灌入演示数据"
run node "$ROOT/scripts/quickstart/seed-demo.mjs" "http://127.0.0.1:$BACKEND_PORT" > "$DATA/seed.out"
sed '$d' "$DATA/seed.out"
printf '[quickstart] seed_seconds=%s\n' "$((SECONDS - START_SECONDS))"
DEMO_ID="$(tail -1 "$DATA/seed.out")"

# ---- 4. 前端与浏览器文档编辑器 ----
cd "$ROOT/frontend"
EDITOR_ENABLED=1
if [ "${AWD_NO_EDITOR:-0}" = "1" ] || [ "${AWD_QUICKSTART_EDITOR:-1}" = "0" ]; then
  EDITOR_ENABLED=0
fi
EDITOR_STATUS="disabled"
EDITOR_DEGRADED="0"
EDITOR_START=$SECONDS

if [ "$EDITOR_ENABLED" = "1" ]; then
  say "准备浏览器文档编辑器（构建包装页并按仓库清单校验 LOWA 引擎与字体）"
  ZETA_DIR="$ROOT/frontend/dist/zetaoffice"
  ZETA_STASH="$DATA/zetaoffice-stash"
  rm -rf "$ZETA_STASH"
  # build:zetaoffice 会清空 dist/zetaoffice；若上次已有已下载资产先暂存，随后仍由 fetch-lowa.mjs 全量重算 SHA256
  if [ -d "$ZETA_DIR/lowa" ]; then
    mkdir -p "$ZETA_STASH"
    mv "$ZETA_DIR/lowa" "$ZETA_STASH/lowa" 2>/dev/null || true
    for font_file in "$ZETA_DIR"/cjk*; do
      [ -e "$font_file" ] && mv "$font_file" "$ZETA_STASH/" 2>/dev/null || true
    done
  fi

  EDITOR_BUILD_OK=1
  if ! run npm run build:zetaoffice; then
    EDITOR_BUILD_OK=0
  fi

  if [ "$EDITOR_BUILD_OK" = "1" ] && [ -d "$ZETA_STASH" ]; then
    mkdir -p "$ZETA_DIR"
    [ -d "$ZETA_STASH/lowa" ] && mv "$ZETA_STASH/lowa" "$ZETA_DIR/lowa" 2>/dev/null || true
    for font_file in "$ZETA_STASH"/cjk*; do
      [ -e "$font_file" ] && mv "$font_file" "$ZETA_DIR/" 2>/dev/null || true
    done
  fi
  rm -rf "$ZETA_STASH"

  EDITOR_FETCH_OK=0
  if [ "$EDITOR_BUILD_OK" = "1" ]; then
    if DEMO_STRICT_ENGINE=1 run node "$ROOT/demo/tools/fetch-lowa.mjs"; then
      if [ -f "$ZETA_DIR/editor.html" ] && [ -f "$ZETA_DIR/lowa/soffice.js" ]; then
        EDITOR_FETCH_OK=1
      fi
    fi
  fi

  if [ "$EDITOR_BUILD_OK" = "1" ] && [ "$EDITOR_FETCH_OK" = "1" ]; then
    EDITOR_STATUS="ready"
    EDITOR_DEGRADED="0"
    printf '[quickstart] editor_status=ready\n'
  else
    # 绝不保留或加载未通过校验的引擎文件，降级为只读预览并照样启动演示
    rm -rf "$ZETA_DIR/lowa" "$ZETA_DIR/editor.html"
    EDITOR_STATUS="failed"
    EDITOR_DEGRADED="1"
    printf '\n! 编辑器没装上，现在只能预览（构建、下载或校验失败；演示照样启动，绝不加载未通过校验的引擎文件）/ Editor could not be installed; preview only for now (build, download, or checksum verification failed; demo will still start without loading unverified engine files)\n' >&2
    printf '[quickstart] editor_status=degraded-preview\n'
  fi
else
  printf '[quickstart] editor_status=disabled\n'
fi
printf '[quickstart] editor_seconds=%s\n' "$((SECONDS - EDITOR_START))"

export AWD_QUICKSTART_PROXY=1
export AWD_QUICKSTART_EDITOR_STATUS="$EDITOR_STATUS"
export VITE_QUICKSTART_EDITOR_DEGRADED="$EDITOR_DEGRADED"
export VITE_QUICKSTART_SAMPLE_DEMO=1
# 「示例」标注只给 seed-demo.mjs 建的这个演示项目（id 由 seed 输出），用户自建项目不标
export VITE_QUICKSTART_DEMO_PROJECT_ID="$DEMO_ID"
export VITE_API_BASE_URL="same-origin"
export AWD_BACKEND_PROXY_TARGET="http://127.0.0.1:$BACKEND_PORT"

say "启动前端（仅监听本机 127.0.0.1:${WEB_PORT}，日志 .quickstart/frontend.log）"
spawn node node_modules/@dcloudio/vite-plugin-uni/bin/uni.js --host 127.0.0.1 --port "$WEB_PORT" > "$DATA/frontend.log" 2>&1
FRONTEND_PID=$LAST_PID
for i in $(seq 1 120); do
  curl -sf --max-time 5 "http://127.0.0.1:$WEB_PORT/" >/dev/null 2>&1 && break
  kill -0 "$FRONTEND_PID" 2>/dev/null || { tail -30 "$DATA/frontend.log"; die "前端启动失败，见 .quickstart/frontend.log"; }
  [ "$i" = 120 ] && die "前端 240 秒内未就绪，见 .quickstart/frontend.log"
  sleep 2
done

run node "$ROOT/scripts/quickstart/auth.mjs" --health "http://127.0.0.1:$BACKEND_PORT"
printf '[quickstart] frontend_ready_seconds=%s\n' "$((SECONDS - START_SECONDS))"

# Existing server-mode session, injected through a private pipe into an owned browser profile.
URL="http://localhost:$WEB_PORT/#/pages/project-overview/project-overview?id=$DEMO_ID"
if [ "${AWD_NO_OPEN:-0}" != "1" ]; then
  spawn node "$ROOT/scripts/quickstart/browser.mjs" "$URL"
  BROWSER_PID=$LAST_PID
  if [ "${AWD_ACCEPTANCE:-0}" = "1" ]; then
    wait "$BROWSER_PID"
    printf '[quickstart] total_seconds=%s\n' "$((SECONDS - START_SECONDS))"
    exit 0
  fi
fi
EDITOR_SUMMARY="已装好"
if [ "$EDITOR_STATUS" = "failed" ]; then
  EDITOR_SUMMARY="编辑器没装上，现在只能预览"
elif [ "$EDITOR_STATUS" = "disabled" ]; then
  EDITOR_SUMMARY="已关闭（AWD_NO_EDITOR=1），仅预览"
fi
printf '\n✓ AI WorkDeck 已就绪：%s\n  编辑器：%s\n  AI：%s\n  演示数据：预置示例（修订建议、依据链接、分叉草稿非现场生成）\n  按 Ctrl-C 停止\n' "$URL" \
  "$EDITOR_SUMMARY" \
  "$([ "${AI_MOCK_ENABLED:-true}" = "false" ] && echo '真实模型（需在设置页配置）' || echo '模拟 AI（无需 Key）')"
if [ -n "${BROWSER_PID:-}" ]; then wait "$BROWSER_PID"; else wait; fi
