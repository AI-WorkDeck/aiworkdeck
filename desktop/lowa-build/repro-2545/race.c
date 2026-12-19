// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2545: a pthread (PROXY_TO_PTHREAD main, like soffice) makes synchronous
// proxied calls to the page main thread; every tenth call runs with the race windows
// open and the caller reuses its stack right after the call returns.
#include <emscripten/emscripten.h>
#include <emscripten/html5.h>
#include <stdio.h>
extern volatile int awd_race, awd_caller_hits, awd_main_hits;
void awd_scribble_last_ctx(void);
int main(void) {
  double sum = 0;
  for (int i = 0; i < 200; i++) {
    awd_race = (i % 10 == 5);
    sum += emscripten_get_device_pixel_ratio();
    if (awd_race) {
      // The caller keeps working (no new proxied call) while the main thread is still in
      // emscripten_proxy_finish, as LibreOffice does after most read()/stat() calls.
      awd_scribble_last_ctx();
      double end = emscripten_get_now() + 100;
      while (emscripten_get_now() < end) {}
    }
    awd_race = 0;
    if (i % 50 == 49) printf("iter %d\n", i + 1);
  }
  printf("DONE %g caller_hits=%d main_hits=%d\n", sum, awd_caller_hits, awd_main_hits);
  return 0;
}
