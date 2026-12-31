#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keys and clicks take effect in the order the user made them, also when the engine was busy in between, and after a
// crash nothing typed lands in front of the title. Real mouse and keyboard input on the real engine.
// Run: LOWA_ENGINE_DIR=<engine> node tests/lowa-e2e/click-then-type.mjs    (ONLY=<regexp> runs matching cases)
import assert from 'node:assert/strict'
import fs from 'node:fs'
import { fileURLToPath } from 'node:url'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const pause = ms => new Promise(r => setTimeout(r, ms))
const only = process.env.ONLY ? new RegExp(process.env.ONLY) : null
preflight()
// debug_busy stands for whatever keeps the engine from answering (a save, a long layout).
const DEBUG = `
  debug_busy(p) { const t = Date.now(); while (Date.now() - t < p.ms) {} return { success: true }; },
  debug_state() {
    const s = { success: true };
    try { const c = ctrl.getSelection(); s.kind = c && c.getImplementationName ? c.getImplementationName() : ''; } catch (e) {}
    try { s.range = ctrl.getSelection().getRangeName(); } catch (e) {}
    try { const v = ctrl.getViewCursor(); s.text = v.getString(); s.cell = viewCursorCellName(v); } catch (e) {}
    try { s.releases = leftReleasesSeen; s.held = !!inputHeldModel; } catch (e) {}
    try { const a = EXEC.sheet_get_active_cell(); if (a.success) s.active = a.address; } catch (e) {}
    try { s.body = xModel.getText().getString(); } catch (e) {}
    return s;
  },`
const server = await startServer({ patchServed(url, body) {
  if (url === '/office_thread.js') return Buffer.from(body.toString('utf8').replace('const EXEC = {', 'const EXEC = {' + DEBUG))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(body.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_busy","debug_state"'))
  return body
} })
const browser = await launchBrowser(await loadPuppeteer())
const results = []
async function check(name, run) {
  if (only && !only.test(name)) return
  try { await run(); results.push(true); console.log('PASS ' + name) }
  catch (e) { results.push(false); console.log('FAIL ' + name + '\n  ' + String(e && e.message || e).slice(0, 700)) }
}
try {
  const page = await openEditor(browser, { viewport: { width: 1200, height: 850 } })
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const state = () => exec('debug_state')
  const settle = async () => { await page.evaluate(() => window.__loExecutor.whenIdle()); await pause(900); await page.evaluate(() => window.__loExecutor.whenIdle()) }
  const busy = ms => page.evaluate(ms => { window.__loExecutor.executeCommand('debug_busy', { ms }) }, ms)
  // as the product does: the engine's own toolbars and window frame are off after every load
  const load = async (name, bytes) => { await exec('load_document', { name, bytes: Array.from(bytes) }); await exec('set_chrome', { all: false }) }
  const toPage = raw => page.evaluate(r => {
    const c = document.getElementById('qtcanvas').getBoundingClientRect(), s = c.width / r.frameWidth
    return { x: c.left + r.x * s, y: c.top + Math.max(0, c.height - r.frameHeight * s) + (r.y + r.height / 2) * s }
  }, raw)
  const locate = async keyword => { // just left of the end of the word; in a table cell the engine gives only its start
    const f = await exec('find_text_locations', { keyword })
    await exec('set_selection', { anchor: f.matches[0].anchorId })
    const raw = await exec('get_cursor_rect', { selectionRects: true })
    await exec('clear_anchors')
    const at = await toPage(raw.selectionRects ? raw.selectionRects.end : raw.nativeCaret)
    return { x: at.x + (raw.selectionRects ? -6 : 30), y: at.y }
  }
  const cdp = await page.createCDPSession()
  const click = (at, o) => page.mouse.click(at.x, at.y, o)
  const shiftUp = async n => { await page.keyboard.down('Shift'); for (let i = 0; i < n; i++) { await page.keyboard.press('ArrowUp'); await pause(80) } await page.keyboard.up('Shift') }

  const TITLE = 'Sales contract for the test'
  const LINES = [TITLE, 'alpha bravo charlie delta echo', 'second paragraph with foxtrot words', 'third paragraph golf hotel india']
  const ROWS = [['no', 'date', 'sum'], ['one', 'aaaa1111', '150'], ['two', 'bbbb2222', '160'], ['three', 'cccc3333', '200']]
  await exec('set_chrome', { all: false }); await pause(1000)
  await exec('ui_command', { name: 'select_all' })
  await exec('replace_selection', { text: LINES.join('\n') + '\n' })
  await exec('insert_table', { rows: ROWS })
  const cellTexts = async () => JSON.stringify(await exec('table_read', { tableIndex: 0, index: 0 }))
  const track = on => exec('set_track_changes', { enabled: on, on })
  const inside = await locate('bbbb2222'), outside = await locate('cccc3333'), first = await locate('aaaa1111')
  const word = await locate('charlie'), start = await locate('bravo'), foxtrot = await locate('foxtrot')
  const undoTo = async (read, base) => { for (let i = 0; i < 14 && await read() !== base; i++) await exec('undo'); assert.equal(await read(), base, 'undo brings the text back') }
  const body = async () => (await state()).body

  // ---- the reported case: Shift+Up over cells, a click, then typing, all while the engine does not answer
  await track(true)
  const base = await cellTexts()
  const place = async (at) => { await click(at); await pause(700); await page.keyboard.press('End'); await pause(300) }
  for (const [name, at, before, ms] of [['inside the marked cells, engine idle', inside, 1500, 0], ['outside, engine idle', outside, 1500, 0],
    ['inside, marked before the pause', inside, 1500, 3000], ['inside, all during the pause', inside, 0, 3000], ['outside, all during the pause', outside, 0, 5000]]) {
    await check('cells, click, type: ' + name, async () => {
      await place(inside)
      if (before) { await shiftUp(2); await pause(before) }
      if (ms) await busy(ms)
      if (!before) { await shiftUp(2); await pause(200) }
      await click(at); await pause(400)
      await page.keyboard.type('nnmm', { delay: 60 })
      await settle()
      const after = await cellTexts()
      assert.equal(after.replace('nnmm', ''), base, 'every cell keeps its text and the four letters are together: ' + after)
      assert.match(after, at === inside ? /b[b2]*nnmm[b2]*/ : /c[c3]*nnmm[c3]*/, 'typed in the clicked cell')
      const end = await state()
      assert.equal(end.cell, at === inside ? 'B3' : 'B4', 'the caret is in the clicked cell'); assert.ok(!end.range, 'no cell is marked: ' + end.range)
      await undoTo(cellTexts, base)
    })
  }
  await check('after the click no cell is marked, and what is typed is all in the clicked cell', async () => {
    for (const [at, cell] of [[inside, 'B3'], [outside, 'B4']]) {
      await place(inside); await busy(3000); await shiftUp(2); await pause(200); await click(at); await settle()
      const s = await state()
      assert.ok(!s.range, 'marked: ' + s.range); assert.equal(s.cell, cell); assert.equal(s.text, '')
      await page.keyboard.type('nnmm', { delay: 60 }); await settle()
      const after = await cellTexts()
      assert.match(after, at === inside ? /b[b2]*nnmm[b2]*/ : /c[c3]*nnmm[c3]*/); assert.equal(after.replace('nnmm', ''), base)
      await undoTo(cellTexts, base)
    }
  })
  await check('the test sees marked cells when there are some', async () => {
    await place(inside); await shiftUp(1); await settle()
    assert.match((await state()).range || '', /B2|B3/)
    await click(inside); await settle()
  })
  await check('two clicks with typing after each, during a pause', async () => {
    await place(inside); await busy(3000)
    await page.keyboard.type('qq', { delay: 60 }); await click(outside); await pause(150); await page.keyboard.type('ww', { delay: 60 })
    await pause(700); await click(first); await pause(150); await page.keyboard.type('yy', { delay: 60 })
    await settle()
    const after = await cellTexts()
    assert.match(after, /bbbb2222qq/); assert.match(after, /c[c3]*ww[c3]*/); assert.match(after, /a[a1]*yy[a1]*/)
    assert.equal(after.replace(/qq|ww|yy/g, ''), base)
    await undoTo(cellTexts, base)
  })

  // ---- double and triple click, drag, Shift+click, scrollbar, toolbar: idle and during a pause with a key before
  await track(false)
  const text = await body()
  for (const ms of [0, 2500]) {
    const when = ms ? ' (during a pause, after a key)' : ' (idle)'
    const begin = async () => { await click(foxtrot); await settle(); if (ms) { await busy(ms); await page.keyboard.press('ArrowLeft') } }
    await check('double click then typing replaces one word' + when, async () => {
      await begin(); await click(word, { count: 2, delay: 30 }); await pause(100); await page.keyboard.type('zz', { delay: 60 }); await settle()
      assert.equal(await body(), text.replace('charlie', 'zz')); await undoTo(body, text)
    })
    await check('triple click selects the sentence' + when, async () => {
      await begin(); await click(word, { count: 3, delay: 30 }); await settle()
      assert.equal((await state()).text.trim(), LINES[1])
    })
    await check('drag selects from press to release' + when, async () => {
      await begin(); await page.mouse.move(start.x, start.y); await page.mouse.down()
      for (let i = 1; i <= 6; i++) { await page.mouse.move(start.x + (word.x - start.x) * i / 6, start.y); await pause(40) }
      await page.mouse.up(); await settle()
      const picked = (await state()).text
      assert.ok(picked.length >= 6 && picked.length <= 10 && LINES[1].includes(picked) && / char/.test(picked), 'picked: ' + picked)
    })
    if (ms) await check('drag still held when the pause ends goes on to the release', async () => {
      await begin(); await page.mouse.move(start.x, start.y); await page.mouse.down(); await page.mouse.move(start.x + 10, start.y)
      await pause(ms + 1200)
      for (let i = 1; i <= 6; i++) { await page.mouse.move(start.x + (word.x - start.x) * i / 6, start.y); await pause(40) }
      await page.mouse.up(); await settle()
      assert.match((await state()).text, / char/)
    })
    await check('Shift+click extends' + when, async () => {
      await click(start); await settle(); if (ms) { await busy(ms); await page.keyboard.press('ArrowLeft') }
      await page.keyboard.down('Shift'); await click(word); await page.keyboard.up('Shift'); await settle()
      assert.match((await state()).text, / char/)
    })
    await check('a toolbar command after a click acts at the click' + when, async () => {
      await begin(); await click(word); await exec('ui_command', { name: 'line_end' }); await page.keyboard.type('.', { delay: 60 }); await settle()
      assert.equal(await body(), text.replace(LINES[1], LINES[1] + '.')); await undoTo(body, text)
    })
    await check('a click on the scrollbar loses no typing' + when, async () => {
      await begin(); await page.mouse.click(1194, 600); await pause(100); await page.keyboard.type('kk', { delay: 60 }); await settle()
      const now = await body()
      assert.equal(now.replace('kk', ''), text); assert.match(now, /foxtrokk|foxtrkk|foxtrotkk/); await undoTo(body, text)
      await click({ x: word.x, y: word.y }); await settle()
    })
    // With the engine idle, text still open in the input method goes with the click, as it always did.
    await check('Chinese input: confirmed text goes to the click before it, nothing is lost' + when, async () => {
      await begin(); await cdp.send('Input.imeSetComposition', { text: 'ceshi', selectionStart: 5, selectionEnd: 5 }); await pause(150)
      await click(word); await pause(150)
      await cdp.send('Input.imeSetComposition', { text: 'zhongwen', selectionStart: 8, selectionEnd: 8 }); await pause(80)
      await cdp.send('Input.insertText', { text: '\u4e2d\u6587' }); await settle()
      const now = await body()
      await undoTo(body, text)
      assert.equal(now.replace('\u4e2d\u6587', '').replace('ceshi', ''), text, now)
      assert.match(now, /char[a-z]*\u4e2d\u6587[a-z]* delta/, 'confirmed at the click')
      if (ms) assert.match(now, /foxt[a-z]*ceshi[a-z]* words/, 'typed before the click')
    })
  }

  // ---- how long from the click to the caret at the new place, engine idle
  await check('time from click to caret', async () => {
    const ms = []
    for (let i = 0; i < 20; i++) {
      const at = i % 2 ? word : foxtrot
      await pause(700)
      const from = JSON.stringify((await exec('get_cursor_rect')).nativeCaret || (await exec('get_cursor_rect')))
      const done = page.evaluate(async (from) => {
        const t = await new Promise(r => window.addEventListener('mousedown', () => r(performance.now()), { once: true, capture: true }))
        for (;;) {
          const r = await window.__loExecutor.executeCommand('get_cursor_rect', {})
          if (JSON.stringify(r.nativeCaret || r) !== from) return performance.now() - t
          if (performance.now() - t > 5000) return NaN
        }
      }, from)
      await pause(30); await click(at); ms.push(Math.round(await done))
    }
    ms.sort((a, b) => a - b)
    console.log('click to caret, 20 times, ms: median ' + (ms[9] + ms[10]) / 2 + ' all ' + ms.join(' '))
    assert.ok(ms.every(Number.isFinite))
  })

  // ---- after a crash: the saved file opens again in a new engine; typing never lands in front of the title
  const reopen = async (name, at, crashed = true) => {
    const bytes = await page.evaluate(async n => Array.from((await window.__loExecutor.executeCommand('export_document', { name: n })).bytes), name)
    const noted = await exec('get_view_position', { ifIndexed: true })
    await load(name, bytes)
    return exec('restore_view_position', { ...(at === 'lost' ? {} : noted), crashed, hold: true })
  }
  await check('crash, caret known: typing goes on where it was', async () => {
    await click(foxtrot); await settle()
    const r = await reopen('a.docx'); await settle()
    assert.equal(r.restored, true)
    await page.keyboard.type('hw', { delay: 60 }); await settle()
    const now = await body()
    assert.ok(now.startsWith(TITLE), now.slice(0, 60)); assert.match(now, /foxtro?hwo?t/)
    await undoTo(body, text)
  })
  await check('crash, caret in a table cell: back in that cell', async () => {
    await click(await locate('bbbb2222')); await settle(); const was = await cellTexts()
    assert.equal((await state()).cell, 'B3')
    const r = await reopen('b.docx'); await settle()
    assert.equal(r.restored, true); await page.keyboard.type('hw', { delay: 60 }); await settle()
    assert.match(await cellTexts(), /b[b2]*hw[b2]*/); assert.equal((await cellTexts()).replace('hw', ''), was); assert.ok((await body()).startsWith(TITLE))
    await undoTo(cellTexts, was)
  })
  await check('crash, caret not known: nothing is written until a click in the text', async () => {
    const r = await reopen('c.docx', 'lost'); await settle(); const text = await body()
    assert.equal(r.restored, false)
    await page.keyboard.type('qqhw', { delay: 60 }); await page.keyboard.press('Enter'); await page.keyboard.press('Delete'); await settle()
    assert.equal(await body(), text, 'nothing written')
    await page.mouse.click(1194, 600); await page.keyboard.type('x'); await settle()
    assert.equal(await body(), text, 'a click on the scrollbar is not a place to type')
    await exec('ui_command', { name: 'page_up' })
    const at = await locate('foxtrot'); await click(at); await page.keyboard.type('hw', { delay: 60 }); await settle()
    const now = await body()
    assert.ok(now.startsWith(TITLE)); assert.match(now, /foxtro?hwo?t/)
    await undoTo(body, text)
  })

  await check('crash, caret not known, then the file is reloaded in place before the click: still nothing until a click', async () => {
    assert.equal((await reopen('c2.docx', 'lost')).restored, false); await settle()
    const bytes = await page.evaluate(async () => Array.from((await window.__loExecutor.executeCommand('export_document', { name: 'c2.docx' })).bytes))
    await load('c2.docx', bytes); await settle(); const text = await body()
    await page.keyboard.type('qqhw', { delay: 60 }); await settle()
    assert.equal(await body(), text, 'nothing written')
    await exec('ui_command', { name: 'page_up' })
    await click(await locate('foxtrot')); await page.keyboard.type('hw', { delay: 60 }); await settle()
    const now = await body()
    assert.ok(now.startsWith(TITLE)); assert.match(now, /foxtro?hwo?t/)
    await undoTo(body, text)
  })

  const E = fileURLToPath(new URL('../../../scripts/eval/fixtures/', import.meta.url))
  // ---- Excel
  const range = async a => JSON.stringify((await exec('sheet_read_range', { range: a })))
  await load('case-ledger.xlsx', fs.readFileSync(E + 'case-ledger.xlsx')); await settle()
  const canvas = await page.evaluate(() => { const c = document.getElementById('qtcanvas').getBoundingClientRect(); return { x: c.left, y: c.top, w: c.width, h: c.height } })
  const p1 = { x: canvas.x + canvas.w * 0.4, y: canvas.y + canvas.h * 0.5 }, p2 = { x: p1.x, y: p1.y + 120 }
  await check('Excel: Shift+Up, click, type during a pause', async () => {
    await click(p2); await settle(); const to = (await state()).active
    await click(p1); await settle(); const from = (await state()).active
    assert.ok(to && from && to !== from, to + ' ' + from)
    const was = await range('A1:J40')
    await busy(3000); await shiftUp(2); await pause(150); await click(p2); await pause(300); await page.keyboard.type('77', { delay: 60 }); await page.keyboard.press('Enter'); await settle()
    const r = await exec('sheet_read_range', { range: to })
    assert.match(JSON.stringify(r), /77/, 'typed in the clicked cell ' + to)
    await undoTo(() => range('A1:J40'), was)
  })
  await check('Excel: after a crash the cell is selected again; not known: a click first', async () => {
    await click(p1); await settle(); const cell = (await state()).active
    assert.equal((await reopen('d.xlsx')).restored, true); await settle()
    assert.equal((await state()).active, cell)
    const was = await range('A1:J40')
    assert.equal((await reopen('d.xlsx', 'lost')).restored, false); await settle()
    await page.keyboard.type('99', { delay: 60 }); await page.keyboard.press('Enter'); await settle()
    assert.equal(await range('A1:J40'), was)
    await click(p2); await page.keyboard.type('55', { delay: 60 }); await page.keyboard.press('Enter'); await settle()
    assert.notEqual(await range('A1:J40'), was)
  })
  // ---- PowerPoint
  await load('case-report.pptx', fs.readFileSync(E + 'case-report.pptx')); await settle()
  await check('PPT: after a crash a click comes first, and the click is seen', async () => {
    const n = (await state()).releases
    await reopen('e.pptx'); await settle()
    assert.equal((await state()).held, true)
    await click(p1); await settle()
    const s = await state()
    assert.equal(s.held, false); assert.equal(s.releases, n + 1)
    await click(p1, { count: 2, delay: 30 }); await settle()
    assert.equal((await state()).releases, n + 3)
  })
} finally { await browser.close(); server.close() }
console.log(`${results.filter(Boolean).length}/${results.length} passed`)
process.exit(!results.length || results.includes(false) ? 1 : 0)
