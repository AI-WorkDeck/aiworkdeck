#!/bin/sh
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# dev-board#2545 repro. Needs emsdk 3.1.65 activated (its proxying.c is identical to the
# allotropia fixed-3.1.65 fork's). Env: WORK = this directory, PATCHES = ../patches.
# Builds race.c against two copies of proxying.c, both instrumented by instrument.py:
#   r10   = the shipped engine (emscripten#28186 backport only)   -> expected HUNG
#   fixed = r10 + emscripten#26582 backport (signal before unlock) -> expected completed
set -e
cd "${WORK:?}"
E=$(dirname "$(command -v emcc)")
P=${PATCHES:-$WORK/../patches}
mkdir -p out/r10/system/lib/pthread out/fixed/system/lib/pthread
for v in r10 fixed; do cp "$E/system/lib/pthread/proxying.c" out/$v/system/lib/pthread/; done
python3 -c "
import importlib.util, pathlib, sys
spec = importlib.util.spec_from_file_location('p', '$P/apply-emscripten-patches.py'); m = importlib.util.module_from_spec(spec); spec.loader.exec_module(m)
f = pathlib.Path('out/r10/system/lib/pthread/proxying.c'); f.write_text(m.patch_no_alloc_under_lock(f.read_text()))"
python3 "$P/apply-emscripten-patches.py" out/fixed
for v in ${VARIANTS:-r10 fixed}; do
  python3 instrument.py out/$v/system/lib/pthread/proxying.c out/proxying.$v.c
  emcc -O2 -pthread -sPROXY_TO_PTHREAD -sEXIT_RUNTIME=0 -sENVIRONMENT=node \
    -I$E/system/lib/pthread -I$E/system/lib/libc/musl/src/internal -I$E/system/lib/libc/musl/arch/emscripten \
    '-Dhidden=__attribute__((visibility("hidden")))' --pre-js pre.js race.c out/proxying.$v.c -o out/race-$v.js
  echo "== $v"
  if timeout 30 node out/race-$v.js; then echo "RESULT $v: completed"; else echo "RESULT $v: HUNG (exit $?)"; fi
done
