#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# 在一台 Ubuntu 24.04（x86_64）服务器上安装、升级、备份整套系统。手册：docs/self-hosting.zh-CN.md
# 每条命令都可以重复运行。以 root 运行。
set -euo pipefail
unset XDG_CONFIG_HOME XDG_CACHE_HOME XDG_DATA_HOME   # 不把当前用户的目录带给服务账号

HERE=$(cd "$(dirname "$(readlink -f "$0")")" && pwd)
ETC=/etc/aiworkdeck; OPT=/opt/aiworkdeck; SRC=$OPT/src; VAR=/var/lib/aiworkdeck; CASE_DATA=/data/aiworkdeck-case; LOGS=/var/log/aiworkdeck
SITE=$OPT/website/app
NODE_VERSION=22.23.2
# 源码从这个仓库被克隆的地址下载：克隆的是自己的 fork，就用自己的 fork
REPO_MAIN=${REPO_MAIN:-$(git -C "$HERE" remote get-url origin 2>/dev/null | grep '^https://' || echo https://github.com/AI-WorkDeck/aiworkdeck.git)}
REPO_WEB=${REPO_WEB:-https://github.com/AI-WorkDeck/aiworkdeck-website.git}
UPSTREAM_HOSTS="www.aiworkdeck.com aiworkdeck.com dl.aiworkdeck.com addin.aiworkdeck.com case.aiworkdeck.com www.workdeck.ai workdeck.ai addin.workdeck.ai case.workdeck.ai www.aiworkdeck.us aiworkdeck.us"

say() { printf '\n== %s\n' "$*"; }
die() { printf '错误：%s\n' "$*" >&2; exit 1; }
# 装哪个版本 = 这个脚本所在仓库签出的版本：正式版标签；不在标签上时是提交号，只能演练
checked_out() {
  local t; t=$(git -C "$HERE" tag --points-at HEAD 2>/dev/null | grep '^v[0-9]' | sort -V | tail -1 || true)
  echo "${t:-$(git -C "$HERE" rev-parse --short=12 HEAD)}"
}
tag_or_rehearsal() { # 版本
  case "$1" in v[0-9]*) return;; esac
  [ "${REHEARSAL:-1}" = 1 ] || die "$1 不是正式版标签，不能正式上线。先换到正式版（换成要装的版本）：$HERE/awd-host.sh upgrade v0.100.0"
  printf '\n**** 注意：%s 不是正式版，只能用来演练，不能正式上线。正式版发布后运行 upgrade 加版本标签换过去。 ****\n' "$1" >&2
}
usage() {
  cat <<'X'
用法：awd-host.sh <命令>
  init                 装系统软件、建账号、生成密钥和配置文件 /etc/aiworkdeck/host.env
  build                下载源码并构建（版本就是这个脚本所在仓库签出的标签）
  install              安装或更新已构建的版本，启动全部服务
  seed                 给插件市场放入初始技能和官方插件（用自己的密钥签名）
  publish <文件夹>     把自己的插件或技能包签名后放进插件市场；改了内容要先把 version 改大
  check                检查全部服务，逐项打印「通过 / 失败」
  try                  演练模式下自动走一遍注册、登录、AI、中转、案件库；再次运行则确认数据还在
  admin                显示后台口令和初始管理员口令
  sms-code             演练模式下显示最近一条短信验证码
  outgoing [秒]        监听一段时间，列出服务器连过的外部域名（默认 60 秒）
  backup               立即备份一次（每天 03:00 也会自动备份）
  restore <备份目录>   从备份恢复；现有数据改名保留
  start-over           演练结束后清空全部账号和数据（旧数据改名保留）；正式使用后会拒绝运行
  check-brand          换了品牌时用：检查网站、加载项、后端里有没有残留上游的名称
  upgrade <版本标签>   换到新版本的脚本，再备份、构建、安装
  rollback             换回上一个版本的程序（数据不动）
X
}

load() {
  [ -f $ETC/host.env ] || die "没有 $ETC/host.env，先运行 init"
  set -a; . $ETC/host.env; . $ETC/secrets.env; set +a
  RELEASE=$(cat $VAR/built 2>/dev/null || true)
  if [ -n "$BRAND_DIR" ]; then # 域名和公钥以品牌文件夹为准，不用填两遍
    [ -f "$BRAND_DIR/brand.json" ] || die "BRAND_DIR 里没有 brand.json：$BRAND_DIR"
    local h; h=$(jq -r '.sites[.sites.default] | [.web.origin, .hosts.cloudBackend, (.hosts.caseLibrary // "")] | map(sub("^https://"; "")) | join(" ")' "$BRAND_DIR/brand.json")
    read -r WWW_HOST CLOUD_HOST CASE_HOST <<< "$h"
    [ -n "$CASE_HOST" ] || die "brand.json 里没有 hosts.caseLibrary"
    [ "$APP_HOST" != app.example.test ] || APP_HOST=app.${WWW_HOST#www.}
    cmp -s <(openssl pkey -in $ETC/registry.key -pubout 2>/dev/null) <(openssl pkey -pubin -in "$BRAND_DIR/keys/registry.pub.pem" 2>/dev/null) \
      || die "$ETC/registry.key 和品牌文件夹里的 keys/registry.pub.pem 不是一对。把建品牌时生成的 registry.key 复制到 $ETC/registry.key（权限 600）"
    openssl pkey -in $ETC/registry.key -pubout -out $ETC/registry.pub.pem 2>/dev/null
  fi
  LISTEN_IPS=${LISTEN_IPS:-}
  SELF_CERT=0
  if [ -z "$TLS_CERT" ]; then SELF_CERT=1; CERT=$ETC/tls/test.crt; KEY=$ETC/tls/test.key; else CERT=$TLS_CERT; KEY=$TLS_KEY; fi
  HOSTS="$WWW_HOST $CLOUD_HOST $CASE_HOST"; [ "$ENABLE_APP" = 1 ] && HOSTS="$HOSTS $APP_HOST"
  APPS="cloud case"; UNITS="aiworkdeck-website aiworkdeck-cloud aiworkdeck-case"
  if [ "$ENABLE_APP" = 1 ]; then APPS="$APPS app"; UNITS="$UNITS aiworkdeck-app"; fi
}
ports_free() { # 别的程序占着 80 或 443 时 nginx 起不来，构建前就说清楚
  local other; other=$(ss -Hltnp '( sport = :80 or sport = :443 )' | awk -v ips="$LISTEN_IPS" '
    /"nginx"/ { next } { ip = $4; sub(/:[0-9]+$/, "", ip) }
    !ips || ip ~ /^(0\.0\.0\.0|\*|\[::\])$/ || index(" 127.0.0.1 " ips " ", " " ip " ") { print $4, $6 }')
  [ -z "$other" ] || die "80 或 443 端口被别的程序占用：
$other
停掉它；如果它只占用一个别的地址，就在 $ETC/host.env 的 LISTEN_IPS 里写这台服务器自己的 IP"
}
cert_ok() { # 自己的证书：文件在、是一对、覆盖全部域名、没过期
  [ $SELF_CERT = 0 ] || return 0
  local h; for h in "$CERT" "$KEY"; do [ -f "$h" ] || die "找不到证书文件：$h（host.env 里的 TLS_CERT、TLS_KEY）"; done
  openssl x509 -in "$CERT" -noout 2>/dev/null || die "$CERT 不是 PEM 格式的证书（文件应以 -----BEGIN CERTIFICATE----- 开头）"
  cmp -s <(openssl x509 -in "$CERT" -noout -pubkey) <(openssl pkey -in "$KEY" -pubout -passin pass: 2>/dev/null) || die "$KEY 和 $CERT 不是一对，或私钥设了密码"
  openssl x509 -in "$CERT" -noout -checkend 0 >/dev/null || die "证书已经过期：$CERT"
  for h in $HOSTS; do openssl x509 -in "$CERT" -noout -checkhost "$h" | grep -q 'does match' || die "证书 $CERT 不包含域名 $h"; done
}
port_of() { case $1 in cloud) echo 9696;; case) echo 9797;; app) echo 9898;; esac; }
user_of() { case $1 in cloud) echo aiworkdeck;; *) echo "aiworkdeck-$1";; esac; }
pg() { (cd / && sudo -u postgres "$@"); }
# 官网的命令都要知道品牌，否则会写回默认品牌的文字；字体取自 npm 包，不连 Google（中国大陆的服务器连不上）
web() { (cd $SITE && sudo -u awdweb -H env ${BRAND_DIR:+"AWD_BRAND_DIR=$BRAND_DIR"} NODE_EXTRA_CA_CERTS=$ETC/tls/ca.crt AWD_WEB_FONTS=npm PATH="$PATH" "$@"); }
jar_of() { find "$1/backend/target" -maxdepth 1 -name 'backend-*.jar' | head -1; }

# ------------------------------------------------------------------ init
cmd_init() {
  [ "$(uname -m)" = x86_64 ] || die "只在 x86_64 上测试过"
  tag_or_rehearsal "$(checked_out)"
  say "安装系统软件"
  export DEBIAN_FRONTEND=noninteractive
  # 镜像卡住时 30 秒后重新连接；新机器可能正在自动更新，最多等 10 分钟
  local apt="apt-get -o DPkg::Lock::Timeout=600 -o Acquire::Retries=5 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30"
  $apt update -qq
  $apt install -y -qq git curl ca-certificates xz-utils unzip zip rsync build-essential python3 brotli openssl jq sudo \
    tcpdump openjdk-21-jdk-headless maven nginx postgresql postgresql-16-pgvector > $LOGS/apt.log 2>&1 || { tail -20 $LOGS/apt.log; die "软件安装失败"; }
  systemctl enable -q --now postgresql@16-main nginx
  if [ "$(node -v 2>/dev/null || true)" != "v$NODE_VERSION" ]; then
    local f=node-v$NODE_VERSION-linux-x64.tar.xz
    curl -fsSL --retry 5 --connect-timeout 30 --speed-limit 1000 --speed-time 30 -o /tmp/$f https://nodejs.org/dist/v$NODE_VERSION/$f
    curl -fsSL --retry 5 --connect-timeout 30 --speed-limit 1000 --speed-time 30 https://nodejs.org/dist/v$NODE_VERSION/SHASUMS256.txt | grep "$f\$" | (cd /tmp && sha256sum -c --quiet -) || die "Node.js 校验失败"
    tar -xJf /tmp/$f -C /usr/local --strip-components=1; rm -f /tmp/$f
  fi
  say "建目录和账号（每个服务一个账号，互相读不到数据）"
  mkdir -p $ETC/tls $OPT $SRC $VAR/acme $OPT/static/{plugin-packs,lowa-engine,update/desktop} /data; chmod 755 $ETC $OPT $VAR
  id awdbuild >/dev/null 2>&1 || useradd -r -m -d $VAR/build -s /usr/sbin/nologin awdbuild
  id awdweb >/dev/null 2>&1 || useradd -r -m -d $OPT/website -s /usr/sbin/nologin awdweb
  id aiworkdeck >/dev/null 2>&1 || useradd -r -M -d $OPT/cloud/home -s /usr/sbin/nologin aiworkdeck
  id aiworkdeck-case >/dev/null 2>&1 || useradd -r -M -d $CASE_DATA/home -s /usr/sbin/nologin aiworkdeck-case
  id aiworkdeck-app >/dev/null 2>&1 || useradd -r -M -d $OPT/app/home -s /usr/sbin/nologin aiworkdeck-app
  chown awdbuild: $SRC
  [ -f $ETC/host.env ] || install -m 600 "$HERE/host.env.example" $ETC/host.env
  touch $ETC/website-extra.env $ETC/backend-extra.env; chmod 600 $ETC/*-extra.env

  say "生成密钥（已有的不动）"
  if [ ! -f $ETC/secrets.env ]; then
    ( umask 077
      for k in WEB_ADMIN KEY_ENCRYPTION MOBILE_BILLING TRANSFER_BILLING COLLAB_DIRECTORY FIRM_AUDIT REF_INTERNAL OBJECT_CONSENT \
               CLOUD_PLATFORM_KEY CASE_PLATFORM_KEY APP_PLATFORM_KEY GIT_TOKEN FEEDBACK SHARED_MEMORY REVALIDATE; do echo "$k='$(openssl rand -base64 32)'"; done
      for k in DB_CLOUD DB_CASE DB_APP; do echo "$k='$(openssl rand -hex 16)'"; done ) > $ETC/secrets.env
    chmod 600 $ETC/secrets.env
  fi
  if [ ! -f $ETC/registry.key ]; then
    (umask 077; openssl genpkey -algorithm ed25519 -out $ETC/registry.key)
    openssl pkey -in $ETC/registry.key -pubout -out $ETC/registry.pub.pem
  fi
  echo "完成。下一步：编辑 $ETC/host.env，然后运行 build"
}

# 测试证书：自己的根证书 + 服务器证书。换域名后会重签
ensure_test_cert() {
  local names="$WWW_HOST,$CLOUD_HOST,$CASE_HOST,$APP_HOST,dysmsapi.aliyuncs.com,dashscope.aliyuncs.com" t=$ETC/tls
  [ -f $t/ca.crt ] || (umask 077; openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -keyout $t/ca.key -out $t/ca.crt -subj "/CN=Self-host test CA" 2>/dev/null)
  if [ "$(cat $t/names 2>/dev/null)" != "$names" ]; then
    ( umask 077; cd $t
      openssl req -newkey rsa:2048 -nodes -keyout test.key -out test.csr -subj "/CN=$WWW_HOST" 2>/dev/null
      printf 'subjectAltName=DNS:%s\nextendedKeyUsage=serverAuth\n' "${names//,/,DNS:}" > ext
      openssl x509 -req -in test.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 825 -out test.crt -extfile ext 2>/dev/null
      echo "$names" > names; rm -f test.csr ext )
  fi
  chmod 755 $t; chmod 644 $t/ca.crt $t/test.crt
  if ! cmp -s $t/ca.crt /usr/local/share/ca-certificates/aiworkdeck-test.crt; then
    install -m 644 $t/ca.crt /usr/local/share/ca-certificates/aiworkdeck-test.crt; update-ca-certificates >/dev/null 2>&1
  fi
}

# ------------------------------------------------------------------ build
website_ref() { # 官网提交：auto = 正式版标签时刻之前的最后一次提交；演练别的分支时，用官网仓里同名的分支
  if [ "$WEBSITE_REF" != auto ]; then echo "$WEBSITE_REF"; return; fi
  local b; b=$(git -C "$HERE" branch --show-current)
  case "$RELEASE" in v[0-9]*) ;; *) [ -n "$b" ] && web git rev-parse -q --verify "refs/remotes/origin/$b^{commit}" && return;; esac
  local at; at=$(sudo -u awdbuild -H git -C $SRC/aiworkdeck log -1 --format=%cI "$RELEASE")
  web git log -1 --before="$at" --format=%H origin/HEAD
}
write_website_env() {
  { cat <<X
NEXT_PUBLIC_AWD_SITE=cn
NEXT_PUBLIC_AWD_ORIGIN_OVERRIDE=https://$WWW_HOST
NEXT_PUBLIC_AWD_ADDIN_ORIGIN_OVERRIDE=https://$CLOUD_HOST
NEXT_PUBLIC_BASE_URL=https://$WWW_HOST
AWD_ADMIN_TOKEN=$WEB_ADMIN
AWD_KEY_ENCRYPTION_SECRET=$KEY_ENCRYPTION
AWD_MOBILE_BILLING_SECRET=$MOBILE_BILLING
AWD_TRANSFER_BILLING_SECRET=$TRANSFER_BILLING
AWD_COLLAB_DIRECTORY_SECRET=$COLLAB_DIRECTORY
AWD_FIRM_AUDIT_URL=http://127.0.0.1:9797
AWD_FIRM_AUDIT_SECRET=$FIRM_AUDIT
AWD_SIGN_IN_CHANGE_READERS=cloud,case
AWD_SHARED_MEMORY_SECRET=$SHARED_MEMORY
AWD_REVALIDATE_TOKEN=$REVALIDATE
PLUGIN_ALLOWED_ORIGINS=https://$CLOUD_HOST
AWD_FEEDBACK_INBOX_BASE=https://$CLOUD_HOST
AWD_FEEDBACK_INBOX_TOKEN=$FEEDBACK
AWD_PLUGIN_SIGNING_KEY="$(cat $ETC/registry.key)"
GW_SIGNUP_GRANT_CENTS=$([ "$REHEARSAL" = 1 ] && echo 1990 || echo "$SIGNUP_GRANT_CENTS")
WEB_AI_ENABLED=1
X
    if [ "$REHEARSAL" = 1 ]; then
      printf '%s\n' AWD_SMS_ACCESS_KEY_ID=rehearsal AWD_SMS_ACCESS_KEY_SECRET=rehearsal AWD_SMS_SIGN_NAME=rehearsal AWD_SMS_TEMPLATE_CODE=rehearsal \
        DASHSCOPE_API_KEY=rehearsal BAILIAN_WORKSPACE_ID=rehearsal BAILIAN_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
    else
      printf '%s\n' "AWD_SMS_ACCESS_KEY_ID=$SMS_ACCESS_KEY_ID" "AWD_SMS_ACCESS_KEY_SECRET=$SMS_ACCESS_KEY_SECRET" "AWD_SMS_SIGN_NAME=$SMS_SIGN_NAME" \
        "AWD_SMS_TEMPLATE_CODE=$SMS_TEMPLATE_CODE" "DASHSCOPE_API_KEY=$DASHSCOPE_API_KEY" "BAILIAN_WORKSPACE_ID=$BAILIAN_WORKSPACE_ID" "BAILIAN_BASE_URL=${BAILIAN_BASE_URL:-}"
    fi
    echo "BAILIAN_AUTHORIZED_MODELS_FILE=$OPT/website/models.json"; echo "BAILIAN_AVAILABLE_MODELS_FILE=$OPT/website/models.json"
    cat $ETC/website-extra.env
  } > $SITE/.env.local
  local ws=$BAILIAN_WORKSPACE_ID; [ "$REHEARSAL" = 1 ] && ws=rehearsal
  jq -n --arg w "$ws" --arg t "$(date -u +%FT%TZ)" --arg m "$AI_MODELS" '{workspaceId:$w,updatedAt:$t,checkedAt:$t,models:($m|split(" "))}' > $OPT/website/models.json
  chown awdweb: $SITE/.env.local $OPT/website/models.json; chmod 600 $SITE/.env.local
}

fetch_repo() { # 目录 地址 账号
  if [ -d "$1/.git" ]; then sudo -u "$3" -H git -C "$1" fetch -q --tags origin; else sudo -u "$3" -H git clone -q "$2" "$1"; fi
}

cmd_build() {
  load; RELEASE=$(checked_out); tag_or_rehearsal "$RELEASE"; ports_free; cert_ok; ensure_test_cert
  say "下载源码（$RELEASE）"
  fetch_repo $SRC/aiworkdeck "$REPO_MAIN" awdbuild
  fetch_repo $SITE "$REPO_WEB" awdweb
  local w=$SRC/build-${RELEASE//\//-} b="sudo -u awdbuild -H env PATH=$PATH JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1"
  [ -n "$BRAND_DIR" ] && b="$b AWD_BRAND_DIR=$BRAND_DIR"
  local commit; commit=$(sudo -u awdbuild -H git -C $SRC/aiworkdeck rev-parse --verify -q "$RELEASE^{commit}") || die "$REPO_MAIN 里没有版本 $RELEASE"
  if [ -d "$w" ]; then sudo -u awdbuild -H git -C "$w" checkout -q -f --detach "$commit"; else sudo -u awdbuild -H git -C $SRC/aiworkdeck worktree add -q --detach "$w" "$commit"; fi

  local done_mark="$w.built" want; want="$commit $CLOUD_HOST $WWW_HOST $ENABLE_APP $BRAND_DIR"
  [ -n "$BRAND_DIR" ] && want="$want $(cd "$BRAND_DIR" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -c1-16)"
  if [ "$(cat "$done_mark" 2>/dev/null)" = "$want" ]; then say "后端、加载项、客户门户已经构建过，跳过"; else
    say "构建后端 $RELEASE（约 5–10 分钟）"
    # 依赖有上千个文件，网络断一下就失败；已下载的会保留，所以重试很快
    local n
    for n in 1 2 3; do
      (cd "$w" && $b mvn -B -U -q -DskipTests -f backend/plugin-api/pom.xml install && $b mvn -B -U -q -DskipTests -Djavacpp.platform=linux-x86_64 -f backend/pom.xml clean package) > $LOGS/backend.log 2>&1 && break
      grep -m3 -E 'ERROR|BUILD' $LOGS/backend.log | sed 's/^\(.\{160\}\).*\(Could not transfer\)/\1 … \2/' | cut -c1-900
      [ $n = 3 ] && die "后端构建失败，完整日志 $LOGS/backend.log"
      grep -qE 'Could not transfer|could not be resolved|Could not resolve' $LOGS/backend.log || die "后端构建失败，完整日志 $LOGS/backend.log"
      echo "依赖下载中断，一分钟后重试第 $n 次"; sleep 60
    done
    say "构建 Office / WPS 加载项"
    (cd "$w/office-addin" && $b npm ci --no-audit --no-fund && $b VITE_ADDIN_SERVER_URL=https://$CLOUD_HOST npm run -s build \
      && $b npm run -s build:deploy -- --url https://$CLOUD_HOST/office-addin --brand-url https://$WWW_HOST && $b npm run -s build:wps -- --url https://$CLOUD_HOST/wps-addin) > $LOGS/addin.log 2>&1 || { tail -20 $LOGS/addin.log; die "加载项构建失败"; }
    say "构建客户门户$([ "$ENABLE_APP" = 1 ] && echo 和浏览器版工作台)"
    (cd "$w/frontend" && $b npm ci --no-audit --no-fund && $b npm run -s build:client-portal) > $LOGS/portal.log 2>&1 || { tail -20 $LOGS/portal.log; die "客户门户构建失败"; }
    if [ "$ENABLE_APP" = 1 ]; then
      # 引擎版本以桌面端发版流程里写的为准
      local engine; engine=$(sed -n 's/.*LOWA_BASE_URL: *\(https[^ ]*\).*/\1/p' "$w/.github/workflows/desktop-build.yml" | head -1)
      (cd "$w/frontend" && $b npm run -s build:h5 && $b npm run -s build:zetaoffice) > $LOGS/app.log 2>&1 || { tail -20 $LOGS/app.log; die "工作台构建失败"; }
      local i; for i in 1 2 3; do $b LOWA_BASE_URL="${LOWA_BASE_URL:-$engine}" node "$w/desktop/scripts/fetch-lowa-assets.js" > $LOGS/lowa.log 2>&1 && break; [ $i = 3 ] && { tail -5 $LOGS/lowa.log; die "编辑器引擎或字体下载失败，重新运行 build 会从断点继续"; }; done
    fi
    echo "$want" | sudo -u awdbuild tee "$done_mark" >/dev/null
  fi

  say "构建官网和网页版编辑器"
  local ref; ref=$(website_ref); [ -n "$ref" ] || die "找不到对应的官网提交，请在 host.env 里写明 WEBSITE_REF"
  echo "官网提交：$ref"
  web git checkout -q -f --detach "$ref"; write_website_env
  { web npm ci --no-audit --no-fund && web npm ci --prefix web-workbench --no-audit --no-fund; } > $LOGS/web.log 2>&1 || { tail -20 $LOGS/web.log; die "官网依赖安装失败"; }
  local i
  for i in 1 2 3; do web npm run -s prepare:assets --prefix web-workbench >> $LOGS/web.log 2>&1 && break; [ $i = 3 ] && { tail -5 $LOGS/web.log; die "网页版编辑器的引擎或字体下载失败"; }; done
  { web npm run -s --if-present brand && web npm run -s build:web && web node scripts/web-artifact.mjs pack && web node scripts/web-artifact.mjs verify public/web "$(web git rev-parse HEAD)"; } >> $LOGS/web.log 2>&1 || { tail -20 $LOGS/web.log; die "网页版编辑器构建失败"; }
  # 官网版本早于 AWD_WEB_FONTS 时，字体仍从 Google 下载几百个文件，断一个就失败，所以重试
  for i in 1 2 3 4 5; do
    web bash scripts/deploy-build-swap.sh > $LOGS/next.log 2>&1 && break
    echo "第 $i 次构建失败：$(grep -m1 -E "Can't resolve|Failed to|rror:" $LOGS/next.log | cut -c1-160)"
    [ $i = 5 ] && { tail -20 $LOGS/next.log; die "官网构建失败，完整日志 $LOGS/next.log"; }
  done
  systemctl is-active -q aiworkdeck-website && systemctl restart aiworkdeck-website
  echo "$RELEASE" > $VAR/built
  say "构建完成：$RELEASE"
}

# ------------------------------------------------------------------ install
write_shared_config() {
  { cat <<X
# awd-host.sh 生成：把所有默认地址指到自己的域名
ai:
  account:
    base-url: https://$WWW_HOST
    default-site: cn
    sites:
      cn:
        base-url: https://$WWW_HOST
        registry-base-url: https://$WWW_HOST/api/registry
        telemetry-ingest-url: https://$WWW_HOST/api/telemetry
        packs-base-url: https://$WWW_HOST/plugin-packs
        account-page-url: https://$WWW_HOST/zh/account
        feedback-ingest-url: https://$CLOUD_HOST/api/feedback/ingest
      intl:
        enabled: false
  plugins:
    registry-url: https://$WWW_HOST/api/registry/plugins
    registry-public-key: |
$(sed 's/^/      /' $ETC/registry.pub.pem)
  packs:
    base-urls: ["https://$WWW_HOST/plugin-packs"]
    revoked-url: https://$WWW_HOST/api/registry/packs/revoked
  skills:
    registry-url: https://$WWW_HOST/api/registry/skills
telemetry:
  ingest-url: https://$WWW_HOST/api/telemetry
feedback:
  upload:
    enabled: false
cloud:
  collab:
    base-url: https://$CASE_HOST
mobile:
  relay:
    base-url: https://$CLOUD_HOST
X
    if [ -n "$SMS_SIGN_NAME" ]; then printf 'sms:\n  sign-name: %s\n  template-code: %s\n' "$SMS_SIGN_NAME" "$SMS_TEMPLATE_CODE"; fi
  } > $ETC/site.yml
  chmod 644 $ETC/site.yml
  # 服务进程自己的 hosts：自己的域名走本机；上游域名指到空地址，万一代码里还有写死的地址也连不出去
  { echo "127.0.0.1 localhost $WWW_HOST $CLOUD_HOST $CASE_HOST $APP_HOST"
    [ "$REHEARSAL" = 1 ] && echo "127.0.0.1 dysmsapi.aliyuncs.com dashscope.aliyuncs.com"
    local h; for h in $UPSTREAM_HOSTS; do case " $WWW_HOST $CLOUD_HOST $CASE_HOST $APP_HOST " in *" $h "*) ;; *) echo "0.0.0.0 $h";; esac; done
  } > $ETC/hosts; chmod 644 $ETC/hosts
}

write_backend_env() { # cloud | case | app
  local d; case $1 in cloud) d=$OPT/cloud;; case) d=$OPT/case;; app) d=$OPT/app;; esac
  { echo "SPRING_CONFIG_ADDITIONAL_LOCATION=file:$ETC/site.yml"; echo "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1"
    case $1 in
      cloud) cat <<X
HOME=$OPT/cloud/home
DB_PASSWORD=$DB_CLOUD
AWD_PLATFORM_KEY_SECRET=$CLOUD_PLATFORM_KEY
SECURITY_CORS_ALLOWED_ORIGINS=https://$CLOUD_HOST,https://$WWW_HOST
MOBILE_BILLING_BASE_URL=http://127.0.0.1:3000
MOBILE_BILLING_SECRET=$MOBILE_BILLING
TRANSFER_BILLING_BASE_URL=http://127.0.0.1:3000
TRANSFER_BILLING_SECRET=$TRANSFER_BILLING
AWD_REF_INTERNAL_SECRET=$REF_INTERNAL
AWD_REF_CASE_BASE_URL=http://127.0.0.1:9797
AWD_GIT_TOKEN_SECRET=$GIT_TOKEN
OBJECTS_CONSENT_INTERNAL_SECRET=$OBJECT_CONSENT
FEEDBACK_OPTIMIZER_TOKEN=$FEEDBACK
X
        if [ -n "$RELAY_OSS_BUCKET" ]; then printf '%s\n' MOBILE_RELAY_OSS_ENABLED=true "MOBILE_RELAY_OSS_ENDPOINT=$RELAY_OSS_ENDPOINT" \
          "MOBILE_RELAY_OSS_BUCKET=$RELAY_OSS_BUCKET" "MOBILE_RELAY_OSS_AK_ID=$RELAY_OSS_AK_ID" "MOBILE_RELAY_OSS_AK_SECRET=$RELAY_OSS_AK_SECRET"; fi ;;
      case) cat <<X
HOME=$CASE_DATA/home
DB_PASSWORD=$DB_CASE
AWD_PLATFORM_KEY_SECRET=$CASE_PLATFORM_KEY
COLLAB_DIRECTORY_BASE_URL=http://127.0.0.1:3000
COLLAB_DIRECTORY_SECRET=$COLLAB_DIRECTORY
AWD_AUDIT_INGEST_SECRET=$FIRM_AUDIT
AWD_REF_INTERNAL_SECRET=$REF_INTERNAL
OBJECTS_CONSENT_INTERNAL_SECRET=$OBJECT_CONSENT
MOBILE_BILLING_BASE_URL=http://127.0.0.1:3000
MOBILE_BILLING_SECRET=$MOBILE_BILLING
X
        ;;
      app) cat <<X
HOME=$OPT/app/home
DB_PASSWORD=$DB_APP
AWD_PLATFORM_KEY_SECRET=$APP_PLATFORM_KEY
AI_MODEL_PROVIDER=awd-cloud
SERVER_PORT=9898
SERVER_FORWARD_HEADERS_STRATEGY=native
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/aiworkdeck_app
SPRING_DATASOURCE_USERNAME=aiworkdeck_app
SPRING_JPA_SHOW_SQL=false
STORAGE_LOCAL_ROOT_PATH=$OPT/app/data
STORAGE_LOCAL_TEMPLATE_PATH=$OPT/app/data/template.docx
STORAGE_MAX_UPLOAD_SIZE=200MB
AI_SKILLS_BUILTIN_DIR=$OPT/app/builtin-skills
AI_PLUGINS_BUNDLED_DIR=$OPT/app/official-plugins
SECURITY_REGISTRATION_MODE=closed
X
        ;;
    esac
    cat $ETC/backend-extra.env
  } > $d/env
  chown root:"$(user_of "$1")" $d/env; chmod 640 $d/env
}

unit() { # 名称 说明 账号 目录 环境文件 启动命令 内存上限 附加行
  cat > /etc/systemd/system/$1.service <<X
# awd-host.sh 生成
[Unit]
Description=$2
After=network.target postgresql@16-main.service
Wants=postgresql@16-main.service

[Service]
User=$3
Group=$3
WorkingDirectory=$4
$5
ExecStart=$6
Restart=always
RestartSec=5
LimitNOFILE=65535
MemoryMax=$7
NoNewPrivileges=true
PrivateTmp=true
ProtectSystem=full
BindReadOnlyPaths=$ETC/hosts:/etc/hosts
$8

[Install]
WantedBy=multi-user.target
X
}

ensure_db() { # cloud | case | app
  local db=aiworkdeck_$1 pw; case $1 in cloud) pw=$DB_CLOUD;; case) pw=$DB_CASE;; app) pw=$DB_APP;; esac
  pg psql -qAtc "select 1 from pg_roles where rolname='$db'" | grep -q 1 || pg psql -qc "CREATE USER $db"
  pg psql -qc "ALTER USER $db WITH PASSWORD '$pw'"
  pg psql -qAtc "select 1 from pg_database where datname='$db'" | grep -q 1 || pg createdb -O $db $db
  pg psql -qd $db -c 'CREATE EXTENSION IF NOT EXISTS vector' 2>/dev/null
}

wait_ready() {
  local i u ok
  for i in $(seq 1 150); do
    ok=1; curl -sf -o /dev/null http://127.0.0.1:3000/robots.txt || ok=0
    for u in cloud case; do curl -sf -o /dev/null http://127.0.0.1:"$(port_of $u)"/api/health/ready || ok=0; done
    if [ "$ENABLE_APP" = 1 ]; then curl -sf -o /dev/null http://127.0.0.1:9898/api/site || ok=0; fi
    [ $ok = 1 ] && { echo "全部服务已就绪（约 $((i * 2)) 秒）"; return 0; }
    sleep 2
  done
  echo "有服务 5 分钟内没有就绪，用 journalctl -u <服务名> -n 50 查看："; systemctl --no-pager --no-legend list-units 'aiworkdeck-*'; return 1
}

cmd_install() {
  load; ports_free; cert_ok; ensure_test_cert
  [ -n "$RELEASE" ] || die "还没有构建，先运行 build"
  tag_or_rehearsal "$RELEASE"
  if [ "$REHEARSAL" != 1 ] && [ -d $VAR/rehearsal ]; then
    die "这台机器上还有演练数据，里面的账号密码是公开的。先运行 start-over 清空，再 install 和 seed"
  fi
  local w=$SRC/build-${RELEASE//\//-} jar i; jar=$(jar_of "$w"); [ -f "$jar" ] || die "找不到后端程序"
  if [ "$REHEARSAL" != 1 ]; then
    [ -n "$SMS_ACCESS_KEY_ID" ] && [ -n "$SMS_SIGN_NAME" ] && [ -n "$DASHSCOPE_API_KEY" ] || echo "提醒：短信或模型没有填全，对应功能不可用"
    [ $SELF_CERT = 0 ] || echo "提醒：还在使用测试证书"
  fi
  say "写配置"
  write_shared_config; write_website_env
  install -m 644 /dev/stdin /etc/nginx/awd-proxy.inc <<'X'
proxy_http_version 1.1;
proxy_set_header Host $host;
proxy_set_header X-Real-IP $remote_addr;
proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
proxy_set_header X-Forwarded-Proto $scheme;
proxy_set_header Authorization $http_authorization;
proxy_set_header Connection "";
proxy_buffering off;
proxy_cache off;
X
  if [ "$DOWNLOADS_READY" = 1 ]; then : > /etc/nginx/awd-downloads.inc; else
    # v0.97.2 的下载按钮和视频页写死指向上游（官网 lib/latest-release.ts、lib/mobile-release.ts、lib/videos.ts）
    printf '%s\n' 'location = /api/download { default_type text/plain; charset utf-8; return 404 "安装包尚未发布"; }' \
      'location ~ ^/[a-zA-Z-]+/videos(/|$) { return 404; }' > /etc/nginx/awd-downloads.inc
  fi
  # 填了 LISTEN_IPS 时，每个地址一行 listen；127.0.0.1 总要有，脚本自己从本机检查
  render() { awk -v ips="$LISTEN_IPS" '/^ *listen [0-9]/ && ips { n = split("127.0.0.1 " ips, a, " "); split("", seen); for (i = 1; i <= n; i++) if (!seen[a[i]]++) { l = $0; sub(/listen /, "listen " a[i] ":", l); print l }; next } { print }' "$HERE/$1" \
    | sed -e "s/@WWW@/$WWW_HOST/g; s/@CLOUD@/$CLOUD_HOST/g; s/@CASE@/$CASE_HOST/g; s/@APP@/$APP_HOST/g; s#@CERT@#$CERT#g; s#@KEY@#$KEY#g"; }
  render nginx.conf.tmpl > /etc/nginx/conf.d/aiworkdeck.conf
  if [ "$ENABLE_APP" = 1 ]; then render nginx-app.conf.tmpl > /etc/nginx/conf.d/aiworkdeck-app.conf; else rm -f /etc/nginx/conf.d/aiworkdeck-app.conf; fi
  if [ "$REHEARSAL" = 1 ]; then render nginx-rehearsal.conf.tmpl > /etc/nginx/conf.d/aiworkdeck-rehearsal.conf; else rm -f /etc/nginx/conf.d/aiworkdeck-rehearsal.conf; fi
  rm -f /etc/nginx/sites-enabled/default

  say "数据库"; for i in $APPS; do ensure_db "$i"; done

  say "放置程序"
  mkdir -p $OPT/cloud/{data,home,var,web/office-addin,web/wps-addin} $OPT/case/web/client $CASE_DATA/{store,home,var}
  rsync -a --delete "$w/office-addin/dist-deploy/" $OPT/cloud/web/office-addin/; rsync -a --delete "$w/office-addin/dist-wps/" $OPT/cloud/web/wps-addin/
  rsync -a --delete "$w/frontend/dist/build/client-portal/" $OPT/case/web/client/
  [ -f $OPT/cloud/data/template.docx ] || cp "$w/docs/template.docx" $OPT/cloud/data/
  [ -f $CASE_DATA/store/template.docx ] || cp "$w/docs/template.docx" $CASE_DATA/store/
  # 大案卷首次克隆会占满内存，给 git 打包设上限
  [ -f $CASE_DATA/home/.gitconfig ] || printf '[pack]\n\twindowMemory = 32m\n\tthreads = 1\n[core]\n\tbigFileThreshold = 20m\n' > $CASE_DATA/home/.gitconfig
  if [ "$ENABLE_APP" = 1 ]; then
    mkdir -p $OPT/app/{data,home,var,web}
    [ -f $OPT/app/data/template.docx ] || cp "$w/docs/template.docx" $OPT/app/data/
    rsync -a --delete "$w/backend/skills/" $OPT/app/builtin-skills/
    # 品牌文件夹里的 skills 随工作台预装；和上游同名的不放，免得盖住上游的
    if [ -n "$BRAND_DIR" ] && [ -d "$BRAND_DIR/skills" ]; then for i in "$BRAND_DIR"/skills/*/; do i=$(basename "$i"); [ -e "$w/backend/skills/$i" ] && echo "提醒：技能 $i 和自带的同名，没有预装" || cp -R "$BRAND_DIR/skills/$i" $OPT/app/builtin-skills/; done; fi
    rsync -a --delete --exclude backend --exclude tests "$w/official-plugins/" $OPT/app/official-plugins/
    rsync -a --delete --exclude /zetaoffice "$w/frontend/dist/build/h5/" $OPT/app/web/; rsync -a --delete "$w/frontend/dist/zetaoffice" $OPT/app/web/
    chown -R aiworkdeck-app: $OPT/app; chmod 755 $OPT/app; chmod -R a+rX $OPT/app/web
  fi
  for i in $APPS; do
    write_backend_env "$i"
    if ! cmp -s "$jar" $OPT/$i/backend.jar; then
      [ -f $OPT/$i/backend.jar ] && mv $OPT/$i/backend.jar $OPT/$i/backend.jar.previous
      cp "$jar" $OPT/$i/backend.jar; touch $VAR/restart-$i
    fi
  done
  chown -R aiworkdeck: $OPT/cloud/{data,home,var}; chown -R aiworkdeck-case: $CASE_DATA; chmod 700 $CASE_DATA $OPT/cloud/{data,home,var}
  chmod 755 $OPT/cloud $OPT/case $OPT/website; chmod -R a+rX $OPT/cloud/web $OPT/case/web $OPT/static

  say "写服务"
  local java="/usr/lib/jvm/java-21-openjdk-amd64/bin/java -XX:+ExitOnOutOfMemoryError"
  unit aiworkdeck-website "Website, accounts, marketplace" awdweb $SITE "Environment=NODE_ENV=production NODE_EXTRA_CA_CERTS=$ETC/tls/ca.crt" \
    "/usr/local/bin/node node_modules/next/dist/bin/next start -H 127.0.0.1 -p 3000" 2048M ""
  unit aiworkdeck-cloud "Cloud backend: Office add-in, mobile relay" aiworkdeck $OPT/cloud/var "EnvironmentFile=$OPT/cloud/env" \
    "$java -Xms256m -Xmx3072m -jar $OPT/cloud/backend.jar --spring.profiles.active=cloud" 4096M ""
  unit aiworkdeck-case "Matter library" aiworkdeck-case $CASE_DATA/var "EnvironmentFile=$OPT/case/env" \
    "$java -Xms256m -Xmx1024m -jar $OPT/case/backend.jar --spring.profiles.active=case" 2048M "ReadWritePaths=$CASE_DATA"
  if [ "$ENABLE_APP" = 1 ]; then
    unit aiworkdeck-app "Browser workbench" aiworkdeck-app $OPT/app/var "EnvironmentFile=$OPT/app/env" "$java -Xms256m -Xmx2048m -jar $OPT/app/backend.jar" 3072M ""
  else systemctl disable -q --now aiworkdeck-app 2>/dev/null || true; fi
  if [ "$REHEARSAL" = 1 ]; then
    install -d -m 700 $VAR/rehearsal; install -m 755 "$HERE/rehearsal-services.py" $VAR/rehearsal/
    printf '[Unit]\nDescription=Rehearsal stand-ins for SMS and AI model\n[Service]\nExecStart=/usr/bin/python3 -I %s/rehearsal/rehearsal-services.py\nRestart=always\n[Install]\nWantedBy=multi-user.target\n' $VAR > /etc/systemd/system/aiworkdeck-rehearsal.service
  else systemctl disable -q --now aiworkdeck-rehearsal 2>/dev/null || true; rm -f /etc/systemd/system/aiworkdeck-rehearsal.service; fi
  # 监控：每分钟查健康状态、内存、磁盘；备份：每天 03:00
  install -m 755 "$w/deploy/ops/awd-health-check.py" /usr/local/sbin/; install -m 644 "$w/deploy/ops/awd-health-check."{service,timer} /etc/systemd/system/
  ( umask 077; cat > $ETC/health-check.env <<X
AWD_HC_TARGETS="cloud=http://127.0.0.1:19696 case=http://127.0.0.1:19797"
AWD_HC_DISK_PATHS="programs=$OPT case=$CASE_DATA backup=$(dirname "$BACKUP_DIR")"
AWD_HC_PHONES=$ALERT_PHONES
AWD_HC_SMS_TEMPLATE=$ALERT_SMS_TEMPLATE_CODE
SMS_SIGN_NAME=$SMS_SIGN_NAME
SMS_ACCESS_KEY_ID=$([ -n "$ALERT_SMS_TEMPLATE_CODE" ] && echo "$SMS_ACCESS_KEY_ID")
SMS_ACCESS_KEY_SECRET=$([ -n "$ALERT_SMS_TEMPLATE_CODE" ] && echo "$SMS_ACCESS_KEY_SECRET")
X
  )
  install -m 755 "$HERE/awd-host.sh" /usr/local/sbin/awd-host-backup.sh
  printf '[Unit]\nDescription=Daily backup\n[Service]\nType=oneshot\nExecStart=/usr/local/sbin/awd-host-backup.sh backup\n' > /etc/systemd/system/aiworkdeck-backup.service
  printf '[Unit]\nDescription=Daily backup\n[Timer]\nOnCalendar=*-*-* 03:00:00\nPersistent=true\n[Install]\nWantedBy=timers.target\n' > /etc/systemd/system/aiworkdeck-backup.timer
  systemctl daemon-reload

  say "启动"
  nginx -t 2>&1 | grep -v "deprecated" | tail -2; systemctl restart nginx
  [ "$REHEARSAL" = 1 ] && systemctl enable -q --now aiworkdeck-rehearsal && systemctl restart aiworkdeck-rehearsal
  systemctl enable -q $UNITS awd-health-check.timer aiworkdeck-backup.timer
  systemctl restart $UNITS; systemctl start awd-health-check.timer aiworkdeck-backup.timer
  wait_ready
  local why; why=$(https_problem); [ -z "$why" ] || { tail -5 /var/log/nginx/error.log; ss -ltnp | grep -E ':(80|443) ' || echo "80 和 443 端口上没有程序在监听"; die "网站打不开：$why"; }
  echo "$RELEASE" > $VAR/installed
}

# ------------------------------------------------------------------ seed / publish
build_publisher() {
  web node_modules/.bin/esbuild scripts/publish-plugin.mts --bundle --platform=node --format=cjs --external:better-sqlite3 \
    --tsconfig=tsconfig.json --outfile=.awd-publish-plugin.cjs --log-level=error
}
cmd_publish() {
  local d=${1:-} s z out; [ -f "$d/manifest.json" ] || die "用法：publish <文件夹>，文件夹里要有 manifest.json"
  jq -e . "$d/manifest.json" >/dev/null || die "manifest.json 不是正确的 JSON"
  while read -r s; do
    [ -f "$d/$s/SKILL.md" ] || [ -f "$d/$s/skill.yml" ] || die "manifest.json 里写了技能 $s，但没有文件 $s/SKILL.md"
  done < <(jq -r '.skills[]?' "$d/manifest.json")
  load; build_publisher; z=$(mktemp -d); chmod 755 "$z"
  (cd "$d" && zip -qr "$z/pack.zip" . -x '.*' -x '*/.*'); chmod 644 "$z/pack.zip"
  out=$(web bash -c "set -a; . ./.env.local; set +a; node .awd-publish-plugin.cjs $z/pack.zip" 2>&1) || true
  rm -rf "$z" $SITE/.awd-publish-plugin.cjs
  case $out in
    *已上架*) echo "已上架：$(jq -r '"\(.name) \(.version)"' "$d/manifest.json")。用户在插件市场里可以安装或更新" ;;
    *version_not_newer*) die "插件市场里已有这个版本或更新的版本。先把 manifest.json 里的 version 改大" ;;
    *no_payload*) die "包里没有技能、模板或页面，没有东西可以上架" ;;
    *) die "没有上架：$(tail -3 <<< "$out" | cut -c1-400)" ;;
  esac
}
cmd_seed() {
  load; local w=$SRC/build-${RELEASE//\//-} z p
  say "初始技能"; web npm run -s seed
  say "官方插件（从源码打包，用自己的密钥签名上架）"
  build_publisher
  z=$(mktemp -d); chmod 755 "$z"
  for p in ${PLUGINS:-calendar clipboard desensitize favorites insight search voice litigation-visual project-im lawfirm-management tabular-review theme-inkwash-zen theme-aurora-glass theme-anime-twilight}; do
    [ -f "$w/official-plugins/$p/manifest.json" ] || { echo "  没有 $p，跳过"; continue; }
    (cd "$w/official-plugins/$p" && zip -qr "$z/$p.zip" manifest.json $(ls -d web l10n themes skill 2>/dev/null || true)); chmod 644 "$z/$p.zip"
    web bash -c "set -a; . ./.env.local; set +a; node .awd-publish-plugin.cjs $z/$p.zip" > "$z/log" 2>&1 && grep -oE '受理通过：.*」' "$z/log" | sed 's/受理通过：/  已上架 /' \
      || { if grep -qE 'exists|已存在|version' "$z/log"; then echo "  已有 $p，跳过"; else echo "  $p 失败：$(tail -1 "$z/log" | cut -c1-160)"; fi; }
  done
  rm -rf "$z" $SITE/.awd-publish-plugin.cjs
}

# ------------------------------------------------------------------ check
https_problem() { # 从本机按正式域名访问官网；打不开时输出 curl 的原因
  local ca=(); [ $SELF_CERT = 1 ] && ca=(--cacert $ETC/tls/ca.crt)
  curl -sS -m 20 -o /dev/null "${ca[@]}" --resolve "$WWW_HOST:443:127.0.0.1" "https://$WWW_HOST/robots.txt" 2>&1 || true
}
cmd_check() {
  load; local bad=0 c="curl -s -m 20"; [ $SELF_CERT = 1 ] && c="$c --cacert $ETC/tls/ca.crt"
  local r=""; local h; for h in $WWW_HOST $CLOUD_HOST $CASE_HOST $APP_HOST; do r="$r --resolve $h:443:127.0.0.1"; done; c="$c $r"
  t() { if [ "$2" = "$3" ]; then echo "通过  $1"; else echo "失败  $1（应为 ${2:-空}，实际 $3）"; bad=1; fi; }
  code() { $c -o /dev/null -w '%{http_code}' "$@" || true; }
  local u; for u in postgresql@16-main nginx $UNITS awd-health-check.timer aiworkdeck-backup.timer; do t "服务 $u" active "$(systemctl is-active $u || true)"; done
  local why; why=$(https_problem); [ -z "$why" ] || echo "网站打不开的原因：$why"
  [ $SELF_CERT = 1 ] || t "证书还有 14 天以上有效期" 是 "$(openssl x509 -in "$CERT" -noout -checkend 1209600 >/dev/null && echo 是 || echo "否，到期日 $(openssl x509 -in "$CERT" -noout -enddate | cut -d= -f2)")"
  t "官网首页" 200 "$(code https://$WWW_HOST/zh)"
  t "官网数据库" 200 "$(code https://$WWW_HOST/api/registry/plugins)"
  t "网页版编辑器页面" 200 "$(code -L https://$WWW_HOST/web/)"
  t "网页版编辑器引擎" "200 br" "$($c -o /dev/null -w '%{http_code} %header{content-encoding}' https://$WWW_HOST/web/editor/lowa/soffice.wasm)"
  t "云后端" '{"status":"UP"}' "$($c https://$CLOUD_HOST/api/health/ready)"
  t "案件库" '{"status":"UP"}' "$($c https://$CASE_HOST/api/health/ready)"
  t "Office 加载项页面" 200 "$(code https://$CLOUD_HOST/office-addin/taskpane.html)"
  t "Office 加载项清单指向自己的域名" 是 "$($c https://$CLOUD_HOST/office-addin/manifest.xml | grep -q "https://$CLOUD_HOST/office-addin/" && echo 是 || echo 否)"
  t "WPS 加载项安装页" 200 "$(code https://$CLOUD_HOST/wps-addin/install.html)"
  t "客户门户" 200 "$(code https://$CASE_HOST/client/)"
  t "案件库 git 要求登录" 401 "$(code "https://$CASE_HOST/git/1.git/info/refs?service=git-upload-pack")"
  [ "$DOWNLOADS_READY" = 1 ] || t "官网下载按钮不指向上游" 404 "$(code "https://$WWW_HOST/api/download?target=mac")"
  t "官网内部接口对外关闭" 404 "$(code -X POST https://$WWW_HOST/api/internal/account)"
  t "云后端内部接口对外关闭" 404 "$(code -X POST https://$CLOUD_HOST/api/internal/ref/list)"
  t "案件库内部接口对外关闭" 404 "$(code -X POST https://$CASE_HOST/api/internal/ref/list)"
  if [ "$ENABLE_APP" = 1 ]; then t "浏览器版工作台" 200 "$(code https://$APP_HOST/)"; t "工作台编辑器引擎" "200 br" "$($c -o /dev/null -w '%{http_code} %header{content-encoding}' https://$APP_HOST/zetaoffice/lowa/soffice.wasm)"; fi
  # 只看这里启动的这一次巡检；刚刚重启服务时，定时巡检留下的告警不算
  while [ "$(systemctl is-active awd-health-check)" = activating ]; do sleep 1; done
  sleep 1; local since hc; since=$(date +%s); systemctl start awd-health-check || true; journalctl --sync
  hc=$(journalctl -u awd-health-check --since "@$since" -o cat --no-pager | grep '^FAIL' || true); t "监控没有告警" "" "$hc"
  echo; echo "版本：$(cat $VAR/installed 2>/dev/null)；插件市场 $($c https://$WWW_HOST/api/registry/plugins | jq 'if type=="array" then length else (.plugins|length) end') 个插件，$($c https://$WWW_HOST/api/registry/skills | jq 'if type=="array" then length else (.skills|length) end') 个技能；最近备份：$(ls -1d "$BACKUP_DIR"/2* 2>/dev/null | tail -1 || true)"
  [ "$REHEARSAL" = 1 ] && echo "注意：现在是演练模式，短信和 AI 都是模拟的"
  [ $bad = 0 ] && echo "全部通过" || { echo "有失败项"; return 1; }
}

cmd_admin() {
  load; echo "官网后台 https://$WWW_HOST/zh/admin 口令：$WEB_ADMIN"
  local i p; for i in $APPS; do
    p=$(journalctl -u aiworkdeck-$i -o cat --no-pager | grep -oP '随机初始口令为：\K\S+' | tail -1 || true)
    echo "$i 管理员 admin 初始口令：${p:-（日志里已没有；只在第一次启动时出现）}"
  done
}
cmd_try() {
  load; [ "$REHEARSAL" = 1 ] || die "只有演练模式能用；正式环境请用真手机号走一遍"
  export WWW_HOST CLOUD_HOST CASE_HOST; CA_FILE=$([ $SELF_CERT = 1 ] && echo $ETC/tls/ca.crt) python3 -I "$HERE/rehearsal-test.py"
}
cmd_sms_code() { load; [ "$REHEARSAL" = 1 ] || die "只有演练模式能看验证码"; sed -nE 's/^SMS ([0-9]+) .*"code": ?"([0-9]+)".*/\1 的验证码：\2/p' $VAR/rehearsal/requests.log | tail -1; }

cmd_outgoing() {
  local s=${1:-60}; echo "监听 $s 秒，期间请正常使用系统……"
  timeout "$s" tcpdump -l -n -i any udp port 53 2>/dev/null | grep -oE ' A\? [^ ]+' | awk '{print $2}' | sed 's/\.$//' | sort | uniq -c | sort -rn || true
  echo "（以上是期间查询过的域名和次数；没有列出 = 没有外连）"
}

# 有残留时最后一行是「有残留」，上面写明在哪个文件里
cmd_check_brand() {
  load; [ -n "$BRAND_DIR" ] || die "没有设置 BRAND_DIR，现在就是默认品牌"
  local w=$SRC/build-${RELEASE//\//-} d bad=0 out
  for d in $SITE/.next/server $SITE/.next/static $SITE/public $OPT/cloud/web $OPT/case/web $OPT/cloud/backend.jar $([ "$ENABLE_APP" = 1 ] && echo $OPT/app/web); do
    if out=$(node "$w/brand/tools/check-output.mjs" --brand "$BRAND_DIR" "$d" 2>&1); then echo "通过  $d"; else echo "失败  $d"; tail -12 <<< "$out" | cut -c1-240; bad=1; fi
  done
  [ $bad = 0 ] && echo "没有残留" || { echo "有残留"; return 1; }
}

# ------------------------------------------------------------------ backup / restore
cmd_backup() {
  load; umask 077; local out="$BACKUP_DIR/$(date +%Y%m%d-%H%M%S)" i; mkdir -p "$out"
  # 顺序不能反：先数据库后文件，恢复后只会多出没人引用的文件，不会缺文件
  for i in $APPS; do pg pg_dump -Fc aiworkdeck_$i > "$out/$i.dump"; done
  web node scripts/backup-db.mjs >/dev/null; cp "$(ls -t $SITE/data/backups/awd-*.db | head -1)" "$out/website.db"
  tar -czf "$out/website.tar.gz" -C $SITE --exclude=data/backups --exclude='data/awd.db*' data
  tar -czf "$out/cloud.tar.gz" -C $OPT/cloud --exclude=home/.cache data home var
  tar -czf "$out/case.tar.gz" -C $CASE_DATA --exclude=home/.cache .
  [ "$ENABLE_APP" = 1 ] && tar -czf "$out/app.tar.gz" -C $OPT/app --exclude=home/.cache data home var
  tar -czf "$out/static.tar.gz" -C $OPT/static plugin-packs
  tar -czf "$out/config.tar.gz" -C $ETC .
  cat $VAR/installed > "$out/RELEASE"; (cd "$out" && sha256sum -- * > SHA256SUMS)
  ls -1d "$BACKUP_DIR"/2* | head -n -"$BACKUP_KEEP" | xargs -r rm -rf
  if [ -n "${BACKUP_COPY_TO:-}" ]; then
    rsync -a -e 'ssh -o BatchMode=yes' "$out" "${BACKUP_COPY_TO%/}/" || die "本机备份已完成，但没能复制到 $BACKUP_COPY_TO"
    echo "已复制到 $BACKUP_COPY_TO"
  fi
  echo "备份完成：$out（$(du -sh "$out" | cut -f1)）"
}

cmd_restore() {
  [ -n "${1:-}" ] && [ -f "$1/SHA256SUMS" ] || die "用法：restore <备份目录>"
  local s t i db; s=$(realpath "$1"); t=$(date +%Y%m%d-%H%M%S)
  (cd "$s" && sha256sum -c --quiet SHA256SUMS) || die "备份文件损坏"
  [ "$(cat $VAR/built 2>/dev/null)" = "$(cat "$s/RELEASE")" ] || die "这份备份来自 $(cat "$s/RELEASE")。先签出并构建它，再恢复：git -C $HERE checkout $(cat "$s/RELEASE") && $HERE/awd-host.sh build"
  systemctl stop 'aiworkdeck-*.service' 2>/dev/null || true
  [ -d $ETC ] && cp -a $ETC $ETC.before-$t; mkdir -p $ETC; tar -xzf "$s/config.tar.gz" -C $ETC
  load
  for i in $APPS; do db=aiworkdeck_$i
    if pg psql -qAtc "select 1 from pg_database where datname='$db'" | grep -q 1; then pg psql -qc "ALTER DATABASE $db RENAME TO \"${db}_before_$t\""; fi
    ensure_db "$i"; pg pg_restore -d $db --clean --if-exists < "$s/$i.dump"
  done
  keep() { if [ -e "$1" ]; then mv "$1" "$1.before-$t"; fi; }
  for i in data home var; do keep $OPT/cloud/$i; done; tar -xzf "$s/cloud.tar.gz" -C $OPT/cloud
  keep $CASE_DATA; install -d -m 700 $CASE_DATA; tar -xzf "$s/case.tar.gz" -C $CASE_DATA
  if [ "$ENABLE_APP" = 1 ]; then for i in data home var; do keep $OPT/app/$i; done; tar -xzf "$s/app.tar.gz" -C $OPT/app; fi
  keep $SITE/data; tar -xzf "$s/website.tar.gz" -C $SITE; cp "$s/website.db" $SITE/data/awd.db; chown -R awdweb: $SITE/data
  tar -xzf "$s/static.tar.gz" -C $OPT/static
  cmd_install
  echo "已恢复到 $s（当时版本 $(cat "$s/RELEASE")）。原有数据保留在 *.before-$t 和数据库 *_before_$t，确认无误后自行删除"
}

# 演练结束、正式上线之前用：全部账号和数据清零。旧数据只改名，不删除
cmd_start_over() {
  load; local t i; t=$(date +%Y%m%d-%H%M%S)
  [ -d $VAR/rehearsal ] || die "这台机器上没有演练数据，已有的都是正式数据，不能清空"
  if [ "${1:-}" != --yes ]; then
    [ -t 0 ] || die "会清空全部账号和数据。确定的话运行 start-over --yes"
    read -r -p "会清空全部账号和数据（旧数据改名保留）。确定请输入 yes：" i; [ "$i" = yes ] || die "已取消"
  fi
  systemctl stop $UNITS aiworkdeck-rehearsal 2>/dev/null || true
  for i in cloud case app; do
    if pg psql -qAtc "select 1 from pg_database where datname='aiworkdeck_$i'" | grep -q 1; then pg psql -qc "ALTER DATABASE aiworkdeck_$i RENAME TO \"aiworkdeck_${i}_before_$t\""; fi
  done
  for i in $OPT/cloud/data $OPT/cloud/home $OPT/cloud/var $OPT/app/data $OPT/app/home $OPT/app/var $CASE_DATA $SITE/data; do
    if [ -e "$i" ]; then mv "$i" "$i.before-$t"; fi
  done
  web git checkout -q -f -- data # 官网仓自带的文件也放在 data 里
  rm -rf $VAR/rehearsal
  echo "已清空。旧数据在 *.before-$t 和数据库 *_before_$t。下一步：install，再 seed"
}

# ------------------------------------------------------------------ upgrade / rollback
cmd_upgrade() {
  [ -n "${1:-}" ] || die "用法：upgrade <版本标签>，例如 upgrade v0.100.1"
  git -C "$HERE" fetch -q --tags origin
  # 先换到新版本，再用新版本的脚本继续
  if [ "$(git -C "$HERE" rev-parse HEAD)" != "$(git -C "$HERE" rev-parse -q --verify "$1^{commit}")" ]; then
    git -C "$HERE" checkout -q --detach "$1" || die "换不到 $1。看看版本写得对不对，是不是改过 $HERE 所在仓库里的文件"
    exec "$HERE/awd-host.sh" upgrade "$1"
  fi
  load; cmd_backup
  [ "$(cat $VAR/installed)" = "$(checked_out)" ] || cp -a $VAR/installed $VAR/previous # 中断后重跑时，不要把新版本记成上一版
  cmd_build; cmd_install; cmd_check
}
cmd_rollback() {
  load; local i prev; prev=$(cat $VAR/previous 2>/dev/null) || die "没有上一个版本"
  for i in $APPS; do [ -f $OPT/$i/backend.jar.previous ] || die "没有上一个版本的程序"; done
  systemctl stop $UNITS
  for i in $APPS; do mv $OPT/$i/backend.jar $OPT/$i/backend.jar.bad; mv $OPT/$i/backend.jar.previous $OPT/$i/backend.jar; done
  if [ -d $SITE/.next-old ]; then rm -rf $SITE/.next-bad; mv $SITE/.next $SITE/.next-bad; mv $SITE/.next-old $SITE/.next; fi
  git -C "$HERE" checkout -q "$prev" || echo "提醒：没能把 $HERE 换回 $prev，请手动 git checkout"
  echo "$prev" > $VAR/installed; echo "$prev" > $VAR/built; rm -f $VAR/previous
  systemctl start $UNITS; wait_ready
  echo "已换回 $prev。数据没有回退；如果新版本改坏了数据，再运行 restore"
}

[ "$(id -u)" = 0 ] || die "请用 root 运行"
mkdir -p $LOGS
case "${1:-}" in restore|publish) [ ! -e "${2:-}" ] || set -- "$1" "$(realpath "$2")";; esac
cd /   # 服务账号读不到 /root；从那里启动的话 git 和 npm 会报没有权限
case "${1:-}" in
  init) cmd_init;; build) cmd_build;; install) cmd_install;; seed) cmd_seed;; publish) cmd_publish "${2:-}";; check) cmd_check;; check-brand) cmd_check_brand;; try) cmd_try;; admin) cmd_admin;; sms-code) cmd_sms_code;;
  outgoing) cmd_outgoing "${2:-}";; backup) cmd_backup;; restore) cmd_restore "${2:-}";; start-over) cmd_start_over "${2:-}";; upgrade) cmd_upgrade "${2:-}";; rollback) cmd_rollback;;
  *) usage; exit 2;;
esac
