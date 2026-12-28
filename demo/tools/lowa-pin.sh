#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Prints the LOWA engine URL pinned by the desktop build, so the demo ships the same engine.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PIN=""
if [ -f "$ROOT/.github/workflows/desktop-build.yml" ]; then
  PIN="$(sed -n 's/^ *LOWA_BASE_URL: *//p' "$ROOT/.github/workflows/desktop-build.yml" | head -1)"
elif [ -f "$ROOT/scripts/quickstart/lowa-pin.txt" ]; then
  PIN="$(tr -d '\r\n' < "$ROOT/scripts/quickstart/lowa-pin.txt")"
fi
[ -n "$PIN" ] || { echo "no LOWA_BASE_URL pin in desktop-build.yml or scripts/quickstart/lowa-pin.txt" >&2; exit 1; }
# The web demo stays on the 1 GB engine r11 when the desktop pin is the 2 GB r12 (dev-board#1939):
# it serves every browser, and Chromium on Windows commits the whole fixed wasm memory per tab.
# From r14 each engine build also ships a 1 GB relink ("-1g"), which the demo takes (dev-board#2210).
# Same rule as engineBaseFor() in desktop/scripts/fetch-lowa-assets.js.
PIN="${PIN/-zh-r12\//-zh-r11/}"
if [[ "$PIN" =~ -zh-r(1[4-9]|[2-9][0-9])/$ ]]; then PIN="${PIN%/}-1g/"; fi
echo "$PIN"
