#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Prints the LOWA engine URL pinned by the desktop build, so the demo ships the same engine.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PIN="$(sed -n 's/^ *LOWA_BASE_URL: *//p' "$ROOT/.github/workflows/desktop-build.yml" | head -1)"
[ -n "$PIN" ] || { echo "no LOWA_BASE_URL pin in desktop-build.yml" >&2; exit 1; }
# The web demo stays on the 1 GB engine r11 when the desktop pin is the 2 GB r12 (dev-board#1939):
# it serves every browser, and Chromium on Windows commits the whole fixed wasm memory per tab.
# r14 and later are served as pinned, 2 GB everywhere (lead decision 2026-12-19, dev-board#2210).
# Same rule as engineBaseFor() in desktop/scripts/fetch-lowa-assets.js.
PIN="${PIN/-zh-r12\//-zh-r11/}"
echo "$PIN"
