#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# patch-gate.sh — 小版本发布纪律的机器强制（增量更新设计 §2.3）。
#
# tag v0.X.Y（Y>0）时校验：与同大版本上一个 tag 相比，
#   1. desktop/ 无改动（仅允许 desktop/package.json 的 version 行）——
#      Electron 壳在 mac 签名密封内，补丁到不了用户手里；
#   2. backend 任何 pom.xml 无改动——补丁只发业务 jar，依赖 lib/ 留在安装包；
#      backend/src/main/java/org/h2 同理：改过的 H2 类写在 lib/ 的 h2 jar 里（dev-board#3130）；
#   3. LOWA 引擎来源（desktop-build.yml 的 LOWA_BASE_URL / fetch-lowa-assets.js）无改动。
#   4. backend/skills 无改动——内置 skill 是安装包独立资源，不在 app.jar 补丁内。
#   6. 编辑器不新请求字体文件——字体（cjk*）只随安装包走，补丁 overlay 不带（dev-board#2231：0.94.2 的
#      编辑器请求 cjk-*-faces.ttc，安装包里没有）。
# 别的品牌不走本脚本：make-update-feed.mjs 比对两次构建的指纹（build-record.mjs），越界同样拒绝。
# 违反任一条 → 构建失败，提示改发大版本 0.(X+1).0。
#
# Usage: patch-gate.sh <tag>   例: patch-gate.sh v0.11.2
set -euo pipefail

TAG="${1:?usage: patch-gate.sh <tag>}"
VER="${TAG#v}"

if ! [[ "$VER" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
  echo "[patch-gate] 非标准版本 tag（$TAG），跳过守门"
  exit 0
fi
X="${BASH_REMATCH[2]}"
Y="${BASH_REMATCH[3]}"
MAJOR="${BASH_REMATCH[1]}.${X}"

if [ "$Y" -eq 0 ]; then
  echo "[patch-gate] $TAG 是大版本首发（Y=0），全量发布不设限"
  exit 0
fi

# Registered full-installer releases (FULL_INSTALLER_RELEASES in release-channel.js, e.g. 0.99.2 → channel 0.100):
# published in a newer channel, so installed X.Y apps get the full installer, not a patch. Only the versions named
# there pass here; every other X.Y.Z (Y>0) is checked below as before.
if node "$(dirname "$0")/release-channel.js" full "$VER"; then
  CHANNEL=$(node "$(dirname "$0")/release-channel.js" channel "$VER")
  echo "[patch-gate] $TAG ships as a full installer in update channel $CHANNEL (not as a $MAJOR patch); patch boundaries do not apply"
  exit 0
fi

# An unregistered X.Y.Z above a registered full-installer release of the same X.Y (0.99.3 after 0.99.2) would reach
# installed X.Y apps as a patch without that release's shell. Refuse it here, before the build, not at manifest time.
if FULL_BEFORE=$(node "$(dirname "$0")/release-channel.js" after-full "$VER"); then
  NEXT_MAJOR="${MAJOR%%.*}.$((X + 1)).0"
  echo "[patch-gate] ❌ 拒绝发布 ${TAG}：${FULL_BEFORE} 已作为整包发布到更新通道 $(node "$(dirname "$0")/release-channel.js" channel "$FULL_BEFORE")，${MAJOR}.x 不能再出补丁版"
  echo "[patch-gate] Refused $TAG: $FULL_BEFORE shipped as a full installer, so a later $MAJOR.x cannot be a patch release."
  echo "[patch-gate] Register $VER in FULL_INSTALLER_RELEASES (desktop/scripts/release-channel.js) first, or release $NEXT_MAJOR instead."
  exit 1
fi

# 同大版本上一个 tag：优先 v0.X.(Y-1)，缺失则取该大版本内比当前小的最大 tag
PREV="v${MAJOR}.$((Y - 1))"
if ! git rev-parse -q --verify "refs/tags/$PREV" >/dev/null; then
  PREV=$(git tag -l "v${MAJOR}.*" | sort -V | awk -v cur="$TAG" '$0 < cur' | tail -1 || true)
fi
if [ -z "${PREV:-}" ]; then
  echo "[patch-gate] 警告：找不到 v${MAJOR}.* 的上一个 tag，无法对比，放行（首个可对比版本从下个小版本开始生效）"
  exit 0
fi
echo "[patch-gate] 对比 $PREV..$TAG"

violations=()

# 1) 进包的 Electron 壳改动。只看真正进 .app 的路径——package.json 的 files
# 字段是 main/** 与 preload/**，加上 build/（entitlements 与图标，进签名与安装器）。
# desktop/scripts/ 与 desktop/tests/ 是 CI 侧产物，不进包：改它们只影响下一个
# 全量安装包的构建方式，对存量用户的 .app 是 no-op，故豁免（否则连"修补丁打包
# 脚本"这种纯 CI 修复都会逼出一个大版本）。
# 品牌目录（dev-board#2619）里装进壳的部分同理：安装包配置、令牌代码、名称/ID/端口/更新源、配色、公钥、图标与安装器美术。
desktop_changed=$(git diff --name-only "$PREV..$TAG" -- desktop/main/ desktop/preload/ desktop/build/ \
  desktop/electron-builder.config.cjs brand/tools/lib/ brand/locales.json \
  'brand/aiworkdeck/*.json' brand/aiworkdeck/keys/ brand/aiworkdeck/logo/ brand/aiworkdeck/art/ || true)
if [ -n "$desktop_changed" ]; then
  violations+=("进包的 Electron 壳有改动（mac 签名密封，补丁到不了用户手里）：$(echo "$desktop_changed" | head -5 | tr '\n' ' ')")
fi
pkg_diff=$(git diff "$PREV..$TAG" -- desktop/package.json | grep -E '^[+-]' | grep -vE '^\+\+\+|^---' | grep -v '"version"' || true)
if [ -n "$pkg_diff" ]; then
  violations+=("desktop/package.json 有 version 以外的改动：$(echo "$pkg_diff" | head -3 | tr '\n' ' ')")
fi

# 2) 后端依赖（pom.xml）
pom_changed=$(git diff --name-only "$PREV..$TAG" -- 'backend/pom.xml' 'backend/**/pom.xml' || true)
if [ -n "$pom_changed" ]; then
  violations+=("backend pom.xml 有改动（依赖 lib/ 只随大版本走）：$pom_changed")
fi

h2_changed=$(git diff --name-only "$PREV..$TAG" -- backend/src/main/java/org/h2/ || true)
if [ -n "$h2_changed" ]; then
  violations+=("改过的 H2 类有改动（写在 lib/ 的 h2 jar 里，只随大版本走）：$(echo "$h2_changed" | tr '\n' ' ')")
fi

# 3) LOWA 引擎来源
engine_diff=$(git diff "$PREV..$TAG" -- .github/workflows/desktop-build.yml | grep -E '^[+-].*LOWA_BASE_URL' || true)
fetch_changed=$(git diff --name-only "$PREV..$TAG" -- desktop/scripts/fetch-lowa-assets.js || true)
if [ -n "$engine_diff" ] || [ -n "$fetch_changed" ]; then
  violations+=("LOWA 引擎来源有改动（引擎只随大版本走）")
fi

# 4) Python 服务依赖（requirements.lock）——服务运行时已搬 native pack，
#    lock 改动走 pack 发版（build-pack + pack-release + publish-pack.sh），不进小版本补丁
req_changed=$(git diff --name-only "$PREV..$TAG" -- '*requirements.lock' || true)
if [ -n "$req_changed" ]; then
  violations+=("requirements.lock 有改动（lock 改动走 pack 发版，不进补丁）：$req_changed")
fi

# 5) 内置 skill 是 resources/skills 下的独立文件，不在 backend-app 的 app.jar
#    中；现有壳没有 skills overlay，不能把仅更新业务 jar 当作已交付 skill 规则。
skills_changed=$(git diff --name-only "$PREV..$TAG" -- backend/skills/ || true)
if [ -n "$skills_changed" ]; then
  violations+=("backend/skills 有改动（内置 skill 只随全量安装包走，不进 app.jar 补丁）：$skills_changed")
fi

# 6) 编辑器请求的字体文件（bundled-fonts.js 的 url / fallbackUrl）。补丁的 zetaoffice-wrapper 排除 cjk*，
#    安装包又是旧 tag 的 fetch-lowa-assets 烤的，所以补丁新请求的字体文件在用户机器上一定 404。
fonts_of() {
  git show "$1:frontend/src/zetaoffice/bundled-fonts.js" 2>/dev/null \
    | grep -oE "(url|fallbackUrl): *'\./[^'/]+'" | sed -E "s/.*'\.\/([^']+)'/\1/" | sort -u || true
}
if git cat-file -e "$PREV:frontend/src/zetaoffice/bundled-fonts.js" 2>/dev/null; then
  new_fonts=$(comm -13 <(fonts_of "$PREV") <(fonts_of "$TAG") | tr '\n' ' ')
  if [ -n "${new_fonts// /}" ]; then
    violations+=("编辑器新请求了字体文件（字体只随安装包走，补丁里没有，用户机器上会 404）：$new_fonts")
  fi
fi

if [ ${#violations[@]} -gt 0 ]; then
  echo ""
  echo "[patch-gate] 小版本 $TAG 含越界变更，拒绝发布："
  for v in "${violations[@]}"; do echo "  - $v"; done
  echo ""
  echo "  处理：删 tag（git push origin :refs/tags/${TAG}），把版本号升为大版本 0.$((X + 1)).0 后重新打 tag。"
  echo "  依据：docs/INCREMENTAL_UPDATE_DESIGN.md §2.2（补丁只含 backend-app / frontend-h5 / zetaoffice-wrapper）。"
  exit 1
fi

echo "[patch-gate] 通过：$TAG 的变更全部在补丁边界内"
