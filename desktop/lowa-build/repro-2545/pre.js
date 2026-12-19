// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2545 repro: page-main-thread heartbeat; exits 0 on DONE, 3 when the main thread stopped ticking.
if (typeof importScripts !== 'function' && !(typeof require === 'function' && require('worker_threads').isMainThread === false)) {
  let last = Date.now(), ticks = 0;
  const hb = setInterval(() => { last = Date.now(); if (++ticks % 10 === 0) console.log("main-thread tick " + ticks) }, 100);
  Module.print = (s) => { console.log(s); if (/^DONE/.test(s)) { console.log('main-thread ticks: ' + ticks); clearInterval(hb); process.exit(0) } };
}
