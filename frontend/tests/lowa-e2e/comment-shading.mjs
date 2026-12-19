// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// dev-board#2199 comment range shading, PR #2262 review findings. Real engine (r14+, which reports comment rects).
//
// 1. Final view: the user's Final view hides deletions in the layout only (dev-board#2237): the model mode stays
//    'all' and the review revision does not move, but the text reflows. The shading must follow: with a long tracked
//    deletion before a commented range, the rectangles move left and the box on screen covers the commented text.
// 2. Typing: a key reports modified and then a caret move. The page must wait for the typing pause before it asks
//    again, and the worker must not re-read the review geometry when the document had no ranged comment and still
//    has none. Measured on the real review document (120 tracked changes), without and with a comment.
//
// Serves whatever editor build is in dist (LOWA_DIST_DIR selects another, for example the build before the fix).
// Run: npm run test:lowa-comment-shading   (LOWA_ENGINE_DIR=<r14 engine>; CJK fonts in dist for the review document)
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { fileURLToPath } from 'node:url'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
let failed = 0
const check = (label, cond, detail) => { console.log((cond ? 'PASS ' : 'FAIL ') + label + (cond ? '' : '  ' + JSON.stringify(detail))); if (!cond) failed++ }

try {
  const page = await openEditor(browser, { clipboard: false })
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.ok(r && r.success !== false, a + ' ' + JSON.stringify(r)); return r }
  const toScreen = (c) => page.evaluate((c2) => { const r = document.querySelector('#qtcanvas').getBoundingClientRect(), s = r.width / c2.frameWidth
    return { x: r.left + c2.x * s, y: r.top + Math.max(0, r.height - c2.frameHeight * s) + (c2.y + c2.height / 2) * s } }, c)
  const boxes = () => page.evaluate(() => [...document.querySelectorAll('.awd-comment-shading > div')].map((el) => el.getBoundingClientRect().toJSON()))
  // After add_comment the new comment window holds the keyboard; reloading the saved bytes hands it back (as in
  // comment-anchor-keys.mjs, which starts every case from a reloaded document).
  const reload = async () => {
    const bytes = await page.evaluate(async () => { const r = await window.__loExecutor.executeCommand('export_document', { name: 'c.docx' }); return r && r.bytes ? Array.from(r.bytes) : [] })
    await ok('load_document', { name: 'c.docx', bytes })
    await sleep(1000)
  }
  const covers = (bs, p) => bs.some((b) => p.x >= b.left && p.x <= b.right && p.y >= b.top && p.y <= b.bottom)

  // ---- 1. Final view moves the rectangles ----
  const DEL = 'Delete this whole leading clause please, '
  const KEEP = 'Commented words'
  await ok('set_track_changes', { on: false })
  await ok('goto', { type: 'start' })
  await ok('insert_at_cursor', { text: 'First paragraph.' }); await ok('insert_paragraph')
  await ok('insert_at_cursor', { text: DEL + KEEP + ' stay here.' })
  await ok('select_paragraph', { index: 1 }); await ok('collapse_selection', { to: 'start' })
  for (let i = 0; i < DEL.length; i++) await ok('move_cursor', { dir: 'right' })
  for (let i = 0; i < KEEP.length; i++) await ok('move_cursor', { dir: 'right', extend: true })
  assert.equal((await ok('get_selection')).text, KEEP)
  await ok('add_comment_at_selection', { comment: 'Shading follows the view.' })
  await reload()
  await ok('set_track_changes', { on: true })
  await ok('select_paragraph', { index: 1 }); await ok('collapse_selection', { to: 'start' })
  for (let i = 0; i < DEL.length; i++) await ok('move_cursor', { dir: 'right', extend: true })
  await ok('delete_selection')
  await ok('set_revision_view', { mode: 'all' })
  await sleep(800)
  const all = await ok('get_comment_shading')
  if (all.supported !== true) {
    // r12/r13 report no comment rects: the layer is a no-op there and nothing here applies.
    console.log('SKIP comment shading: this engine reports no comment rects (r14+ only)')
    await browser.close(); server.close(); process.exit(0)
  }
  check('All view: the commented range has rectangles', all.supported === true && all.comments.length === 1 && all.comments[0].rects.length > 0, all)

  await ok('set_revision_view', { mode: 'final' })
  check('Final view is the layout-only one (dev-board#2237): the model stays inline', (await ok('set_revision_view')).mode === 'final')
  await sleep(800)
  const fin = await ok('get_comment_shading')
  const x0 = (r) => r.comments[0]?.rects[0]?.[0]
  check('Final view: the rectangles move left with the reflowed text', fin.comments.length === 1 && x0(fin) < x0(all), { all: all.comments, final: fin.comments })
  await ok('select_paragraph', { index: 1 }); await ok('collapse_selection', { to: 'start' })
  for (let i = 0; i < 4; i++) await ok('move_cursor', { dir: 'right' }) // Comm|ented, counted in what Final view shows
  await sleep(600)
  const mid = await toScreen((await ok('get_cursor_rect')).nativeCaret)
  const bs = await boxes()
  check('Final view: the box on screen covers the commented text', covers(bs, mid), { mid, boxes: bs })
  await ok('set_revision_view', { mode: 'all' })

  // ---- 2. Typing on the review document: page asks once per pause, worker skips the geometry without comments ----
  const QA_DOC = Array.from(fs.readFileSync(fileURLToPath(new URL('./fixtures/review-tracked-comment.docx', import.meta.url))))
  await page.evaluate(() => {
    const ex = window.__loExecutor, orig = ex.executeCommand
    window.__shade = []
    ex.executeCommand = async (a, p, o) => {
      if (a !== 'get_comment_shading') return orig(a, p, o)
      const t = performance.now(), r = await orig(a, p, o)
      window.__shade.push({ at: t, ms: performance.now() - t, geometryRead: r && r.geometryRead })
      return r
    }
  })
  const results = {}
  for (const withComment of [false, true]) {
    await ok('load_document', { name: 'review.docx', bytes: QA_DOC })
    await sleep(1500)
    await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: 'all' })
    await ok('select_paragraph', { index: 2 }); await ok('collapse_selection', { to: 'start' })
    if (withComment) {
      for (let i = 0; i < 2; i++) await ok('move_cursor', { dir: 'right', extend: true })
      await ok('add_comment_at_selection', { comment: 'typing probe' })
      await reload()
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: 'all' })
      await ok('select_paragraph', { index: 2 }); await ok('collapse_selection', { to: 'start' })
    }
    await sleep(1500)
    await ok('get_doc_kind')
    await page.evaluate(() => { window.__shade.length = 0 })
    await page.focus('[data-lo-ime]')
    const KEYS = 'typingprobe'
    const t0 = Date.now()
    for (const k of KEYS) { await page.keyboard.press(k); await sleep(90) }
    const typedMs = Date.now() - t0
    const d0 = Date.now(); await ok('get_doc_kind'); const drainMs = Date.now() - d0 // queue left behind the last key
    const during = await page.evaluate(() => window.__shade.length)
    await sleep(1500)
    const log = await page.evaluate(() => window.__shade.slice())
    const label = withComment ? 'with a ranged comment' : 'without comments'
    const r = { keys: KEYS.length, typedMs, drainMs, callsWhileTyping: during, callsTotal: log.length,
      geometryReads: log.filter((x) => x.geometryRead).length, shadingMs: Math.round(log.reduce((s, x) => s + x.ms, 0)),
      maxShadingMs: Math.round(Math.max(0, ...log.map((x) => x.ms))) }
    results[label] = r
    console.log('MEASURE ' + label + ' ' + JSON.stringify(r))
    const para = (await ok('get_paragraph', { index: 2 })).text
    check(`typing ${label}: the keys landed`, para.includes(KEYS), para.slice(0, 40))
    check(`typing ${label}: no shading read while typing (the edit waits for the pause)`, during === 0, r)
    check(`typing ${label}: one shading read after the pause`, log.length === 1, r)
    if (withComment) check(`typing ${label}: the geometry is read again after the edit`, r.geometryReads === 1, r)
    else check(`typing ${label}: no geometry read (no ranged comment before or after)`, r.geometryReads === 0, r)
  }
} finally { await browser.close(); server.close() }
console.log(failed ? `${failed} FAILED` : 'all passed')
process.exit(failed ? 1 : 0)
