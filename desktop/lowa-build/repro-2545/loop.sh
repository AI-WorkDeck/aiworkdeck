#!/bin/sh
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Build once (run.sh), then rerun each variant N times.
sh "${WORK}/run.sh" > /dev/null 2>&1
cd "${WORK}"
for v in r10 fixed; do for n in 1 2 3 4 5; do
  if timeout 15 node out/race-$v.js > out/log-$v-$n.txt 2>&1; then r=completed; else r="HUNG($?)"; fi
  echo "$v run $n: $r; last lines: $(tail -2 out/log-$v-$n.txt | tr '\n' '|')"
done; done
