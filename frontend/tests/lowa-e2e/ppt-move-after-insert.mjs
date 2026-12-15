#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real engine (dev-board#2301): in a new deck, after four 「+新建幻灯片」, the first 「上移本页」 from the last slide
// must land, and 「移至末页」 must leave the moved slide selected (it selected slide N-1). Same calls as the toolbar:
// slide_add_page {position: current, layout: 1}, get_ui_state, slide_move_page {slideNumber: current, toPosition}.
// Part 1 covers the other half of the fix (ensureSlideSorterShell): .uno:MovePage* is served only by the slide
// sorter's view shell, which the engine had not created yet when the host hid the chrome. After an idle with the
// chrome hidden, the first move must still land and leave that shell in place (.uno:PagesPerRow enabled).
// Run: node tests/lowa-e2e/ppt-move-after-insert.mjs   (PPT_MOVE_WORKER=dist for the old worker)
import fs from 'node:fs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const useSource = process.env.PPT_MOVE_WORKER !== 'dist'
// Test-only probe appended to the served worker: get_ui_state {__sorterProbe: true} reports whether the slide sorter
// shell exists (its slot .uno:PagesPerRow is enabled). Rides on an existing action because the host allowlists actions.
const SORTER_PROBE = `
;(function () {
  const base = EXEC.get_ui_state;
  EXEC.get_ui_state = function (p) {
    if (!(p && p.__sorterProbe)) return base.apply(this, arguments);
    let enabled = null;
    try {
      const h = { val: new css.util.URL({ Complete: '.uno:PagesPerRow' }) };
      css.util.URLTransformer.create(context).parseStrict(h);
      const d = ctrl.getFrame().queryDispatch(h.val, '', 0);
      if (d) {
        const l = zetajs.unoObject([css.frame.XStatusListener], { statusChanged(e) { enabled = !!e.IsEnabled; }, disposing() {} });
        d.addStatusListener(l, h.val);
        d.removeStatusListener(l, h.val);
      }
    } catch (e) { return { success: false, message: String(e) }; }
    return { success: true, sorterShell: enabled === true };
  };
})();
`
preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url !== '/office_thread.js') return bytes
  const src = useSource ? fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url)) : bytes
  return Buffer.concat([Buffer.from(src), Buffer.from(SORTER_PROBE)])
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (detail ? '  — ' + detail : '')); if (!ok) failures++ }
try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success !== true) throw new Error(a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const bytes = Array.from(fs.readFileSync(new URL('../../../backend/src/main/resources/new-document/blank-16x9.pptx', import.meta.url)))
  const sorterShell = async () => (await ok('get_ui_state', { __sorterProbe: true })).sorterShell
  {
    // Part 1: the Electron order. Hide the chrome right after load, let the engine sit idle past sd's configuration
    // retries (0.1 s, 1 s, then every 10 s), then move. Without ensureSlideSorterShell the move is a no-op.
    await ok('load_document', { name: 'sorter.pptx', bytes, authorName: '测试用户' })
    await ok('set_chrome', { menubar: false, statusbar: false, toolbars: false })
    await new Promise((r) => setTimeout(r, Number(process.env.SORTER_IDLE_MS ?? 25000)))
    // Precondition: if the engine ever creates the shell on its own, this part no longer tests anything.
    check('part 1: slide sorter shell missing after load with hidden chrome (precondition)', (await sorterShell()) === false)
    await ok('slide_add_page', { position: 1, layout: 1 })
    await ok('slide_add_page', { position: 2, layout: 1 })
    const up = await exec('slide_move_page', { slideNumber: 3, toPosition: 2 })
    const s1 = await ok('get_ui_state', {})
    const i1 = s1.impress || s1
    check('part 1: first move up after an idle with hidden chrome lands, 2 / 3', up && up.success === true && i1.slideNumber === 2 && i1.slideCount === 3, JSON.stringify({ r: up && (up.message || up.success), cur: i1.slideNumber }))
    check('part 1: the slide sorter shell exists after the move', (await sorterShell()) === true)
    check('part 1: native chrome stays hidden', (await ok('set_chrome', {})).visible.all === false)
  }
  await ok('load_document', { name: 'deck.pptx', bytes, authorName: '测试用户' })
  await ok('set_chrome', { menubar: false, statusbar: false, toolbars: false })
  const state = async () => { const s = await ok('get_ui_state', {}); const i = s.impress || s; return { cur: i.slideNumber, total: i.slideCount } }
  // Like a user: the app autosaves after each edit (export_document), and the engine then sits idle for a few
  // seconds. The lost move needs that idle time with the native chrome hidden (MOVE_IDLE_MS=0 does not show it).
  const idle = Number(process.env.MOVE_IDLE_MS ?? 6000)
  const insert = async () => { const { cur } = await state(); await ok('slide_add_page', { position: cur, layout: 1 }); await state(); await ok('export_document', { name: 'deck.pptx' }); await new Promise((r) => setTimeout(r, idle)) }
  const move = async (to) => { const { cur } = await state(); return exec('slide_move_page', { slideNumber: cur, toPosition: to }) }
  for (let i = 0; i < 4; i++) await insert()
  let s = await state()
  check('four new slides: on 5 / 5', s.cur === 5 && s.total === 5, JSON.stringify(s))
  for (const round of [1, 2]) {
    const total = (await state()).total
    const up = await move(total - 1)
    s = await state()
    check(`round ${round}: move up from the last slide lands, ${total - 1} / ${total}`, up && up.success === true && s.cur === total - 1, JSON.stringify({ r: up && (up.message || up.success), s }))
    await ok('slide_goto', { slideNumber: 1 })
    const last = await move(total)
    s = await state()
    check(`round ${round}: move to end selects the moved slide, ${total} / ${total}`, last && last.success === true && s.cur === total, JSON.stringify({ r: last && (last.message || last.success), s }))
    check(`round ${round}: native chrome stays hidden`, (await ok('set_chrome', {})).visible.all === false)
    await insert()
  }
} finally {
  await browser.close()
  server.close()
}
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
