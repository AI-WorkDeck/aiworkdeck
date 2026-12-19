#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Add test hooks to a copy of the fork's proxying.c (dev-board#2545 repro).

Usage: instrument.py <proxying.c> <out.c>

Two busy-wait windows model preemption at the two points the race needs, and only when
the test sets awd_race: the caller pauses right after enqueueing its synchronous call
(so it has not entered pthread_cond_wait yet), and the page main thread pauses right
after it releases ctx->sync.mutex in emscripten_proxy_finish. awd_scribble_last_ctx()
lets the caller overwrite its finished ctx the way reused stack would. Upstream's order
(signal, then unlock) is immune to this; the fork's order (unlock, then signal) is not.
"""
import sys
from pathlib import Path

src = Path(sys.argv[1]).read_text()

caller_anchor = '''  if (!do_proxy(q, target_thread, (task){call_with_ctx, cancel_ctx, &ctx})) {
    em_proxying_ctx_deinit(&ctx);
    return 0;
  }
'''
assert src.count(caller_anchor) == 1, 'caller anchor'
src = src.replace(caller_anchor, caller_anchor + '  awd_last_ctx = &ctx;\n  if (awd_race) awd_caller_hits++;\n  awd_window(awd_caller_ms);\n')

finish_start = src.index('void emscripten_proxy_finish(em_proxying_ctx* ctx) {')
unlock = '    pthread_mutex_unlock(&ctx->sync.mutex);\n'
i = src.index(unlock, finish_start)
assert i < src.index('} else {', finish_start), 'unlock must be in the SYNC branch'
src = src[:i + len(unlock)] + '    if (awd_race) awd_main_hits++;\n    awd_window(awd_main_ms);\n' + src[i + len(unlock):]

hooks = '''
/* ---- dev-board#2545 test hooks ---- */
#include <emscripten/emscripten.h>
volatile int awd_race = 0, awd_caller_hits = 0, awd_main_hits = 0;
double awd_caller_ms = 20, awd_main_ms = 60;
static struct em_proxying_ctx* volatile awd_last_ctx;
static void awd_window(double ms) {
  if (!awd_race) return;
  double end = emscripten_get_now() + ms;
  while (emscripten_get_now() < end) {}
}
/* A finished waiter-looking block: prev = NULL, state = SIGNALED (1). */
static int awd_fake_waiter[5] = {0, 0, 1, 0, 0};
void awd_scribble_last_ctx(void) {
  struct em_proxying_ctx* c = awd_last_ctx;
  memset(c, 0, sizeof *c);
  c->sync.cond.__u.__p[5] = awd_fake_waiter; /* musl _c_tail */
}
'''
marker = '#include "threading_internal.h"\n'
assert src.count(marker) == 1
# The ctx struct is defined later in the file; declare hooks early, define the scribble at the end.
src = src.replace(marker, marker + '''
static struct em_proxying_ctx* volatile awd_last_ctx;
static void awd_window(double ms);
extern double awd_caller_ms, awd_main_ms;
extern volatile int awd_race, awd_caller_hits, awd_main_hits;
''')
hooks = hooks.replace('static struct em_proxying_ctx* volatile awd_last_ctx;\n', '')
Path(sys.argv[2]).write_text(src + hooks)
