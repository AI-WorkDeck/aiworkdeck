#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# Build the browser workbench + editor engine for the demo into <out>/web and <out>/official-plugins.
# Used by demo/Dockerfile and demo/run.sh, so both paths ship the same bytes.
#   usage: demo/tools/build-web.sh <out-dir>
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT="$(mkdir -p "$1" && cd "$1" && pwd)"

# The editor engine (LibreOffice/WASM, ~50 MB) is pinned by the desktop build; read the same pin.
LOWA_BASE_URL="${LOWA_BASE_URL:-$("$ROOT/demo/tools/lowa-pin.sh")}"

cd "$ROOT/frontend"
[ -d node_modules ] || npm ci --no-audit --no-fund
# The workbench talks to the backend through the same origin it was loaded from (demo/serve.mjs proxies /api).
# The placeholder below is turned into the expression `location.origin` after the build.
VITE_API_BASE_URL=__AWD_DEMO_ORIGIN__ npm run build:h5
npm run build:zetaoffice
cd "$ROOT"
if [ -n "${AWD_DEMO_LOWA_DIR:-}" ]; then
  # engine already downloaded (Docker keeps it in its own cached layer): reuse its lowa/ and cjk* fonts
  cp -R "$AWD_DEMO_LOWA_DIR/lowa" frontend/dist/zetaoffice/lowa
  cp "$AWD_DEMO_LOWA_DIR"/cjk* frontend/dist/zetaoffice/
else
  LOWA_BASE_URL="$LOWA_BASE_URL" node desktop/scripts/fetch-lowa-assets.js
fi

rm -rf "$OUT/web" "$OUT/official-plugins"
mkdir -p "$OUT/web"
cp -R frontend/dist/build/h5/. "$OUT/web/"
cp -R frontend/dist/zetaoffice "$OUT/web/zetaoffice"
cp -R official-plugins "$OUT/official-plugins"

# build:h5 rewrites the tracked official-plugins/*/web outputs; the copy above has them, so put the checkout back
if git -C "$ROOT" rev-parse --git-dir >/dev/null 2>&1; then
  git -C "$ROOT" checkout -q -- official-plugins && git -C "$ROOT" clean -fdq official-plugins
fi

N=0
for f in $(grep -rl "__AWD_DEMO_ORIGIN__" "$OUT/web" --include='*.js'); do
  perl -pi -e 's/(["\x27`])__AWD_DEMO_ORIGIN__\1/location.origin/g' "$f"
  N=$((N+1))
done
if grep -rq "__AWD_DEMO_ORIGIN__" "$OUT/web"; then echo "placeholder left in the bundle" >&2; exit 1; fi
echo "web build ready: $OUT/web ($N bundle(s) patched)"
