#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Prints the LOWA engine URL pinned by the desktop build, so the demo ships the same engine.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
PIN="$(sed -n 's/^ *LOWA_BASE_URL: *//p' "$ROOT/.github/workflows/desktop-build.yml" | head -1)"
[ -n "$PIN" ] || { echo "no LOWA_BASE_URL pin in desktop-build.yml" >&2; exit 1; }
echo "$PIN"
