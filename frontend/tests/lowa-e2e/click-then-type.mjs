#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keys and clicks take effect in the order the user made them, also when the engine was busy in between, and after a
// crash nothing typed lands in front of the title. Real mouse and keyboard input on the real engine.
// Run: LOWA_ENGINE_DIR=<engine> node tests/lowa-e2e/click-then-type.mjs    (ONLY=<regexp> runs matching cases)
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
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
    try { s.body = xModel.getText().getString(); s.modified = xModel.isModified(); } catch (e) {}
    return s;
  },
  debug_view(p) { const t = performance.now(); let v; for (let i = 0; i < p.n; i++) v = viewShown(); return { success: true, v: v, ms: (performance.now() - t) / p.n }; },
  debug_keep(p) { self.__keep = p.n; return { success: true }; },
  debug_count_field() {
    const f = xModel.createInstance('com.sun.star.text.TextField.CharacterCount'), v = ctrl.getViewCursor();
    v.getText().insertTextContent(v, f, false); xModel.getTextFields().refresh(); return { success: true };
  },
  debug_same(p) { self.__same = p.on ? holdSelection() : null; return { success: !p.on || !!self.__same }; },`
const server = await startServer({ patchServed(url, body) {
  if (url === '/office_thread.js') return Buffer.from(body.toString('utf8').replace('const EXEC = {', 'const EXEC = {' + DEBUG)
    .replace('async get_click_seen(p) {', m => m + ' if (self.__same) goToPlace(self.__same);') // Writer reports the click and keeps the selection
    .replace('\n        else insertTextAtCursor(vc, text);', '\n        else if (!(self.__keep != null && self.__keep-- <= 0)) insertTextAtCursor(vc, text);')) // after the first n, the engine loses what is typed
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(body.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_busy","debug_state","debug_same","debug_view","debug_keep","debug_count_field"'))
  return body
} })
const browser = await launchBrowser(await loadPuppeteer())
const results = []
let restore = async () => {} // after a failed case, so that the next one starts from the same document
async function check(name, run) {
  if (only && !only.test(name)) return
  try { await run(); results.push(true); console.log('PASS ' + name) }
  catch (e) {
    await restore().catch(x => console.log('  not put back: ' + x.message))
    results.push(false); console.log('FAIL ' + name + '\n  ' + String(e && e.message || e).slice(0, 700)) }
}
// window.__toQt: presses and releases reach the engine's own listeners this many ms late, or not at all.
function lateMouse() {
  window.__toQt = { late: 0, drop: false, listeners: 0 }
  // ahead of the editor's own listeners: a press it holds back goes no further
  for (const t of ['keydown', 'mousedown', 'mouseup']) window.addEventListener(t, e => { if (e.isTrusted) (window.__order ||= []).push([t, e.timeStamp]) }, true)
  const add = EventTarget.prototype.addEventListener
  EventTarget.prototype.addEventListener = function (type, fn, o) {
    if (!/^mouse(down|up)$/.test(type) || this.id !== 'qtcanvas' || !/soffice/.test(new Error().stack)) return add.call(this, type, fn, o)
    window.__toQt.listeners++
    return add.call(this, type, function (e) {
      if (window.__toQt.drop) return
      if (window.__toQt.late) setTimeout(() => fn.call(this, e), window.__toQt.late)
      else return fn.call(this, e)
    }, o)
  }
}
try {
  const page = await openEditor(browser, { viewport: { width: 1200, height: 850 }, beforeLoad: lateMouse })
  await page.addStyleTag({ content: '#verify, #vlog { pointer-events: none }' }) // the bar and the log of ?verify lie over the document
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const state = () => exec('debug_state')
  const settle = async () => { await page.evaluate(() => window.__loExecutor.whenIdle()); await pause(900); await page.evaluate(() => window.__loExecutor.whenIdle()) }
  const busy = ms => page.evaluate(ms => { window.__loExecutor.executeCommand('debug_busy', { ms }) }, ms)
  // as the product does: the engine's own toolbars and window frame are off after every load
  const load = async (name, bytes) => {
    const documentGeneration = await page.evaluate(() => (window.generation = crypto.randomUUID()))
    const loaded = await exec('load_document', { name, bytes: Array.from(bytes), documentGeneration })
    assert.equal(loaded.documentGeneration, documentGeneration)
    await exec('set_chrome', { all: false })
  }
  const reopenDisk = async (name, read) => {
    const bytes = await page.evaluate(async n => Array.from((await window.__loExecutor.executeCommand('export_document', { name: n })).bytes), name)
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'click-order-'))
    try {
      const file = path.join(dir, name)
      fs.writeFileSync(file, Uint8Array.from(bytes))
      const fresh = await openEditor(browser)
      try {
        const run = (a, p = {}) => fresh.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
        assert.ok((await run('load_document', { name, bytes: Array.from(fs.readFileSync(file)) })).success)
        console.log('reopened in a fresh engine', name, fs.statSync(file).size, 'bytes')
        return await read(run)
      } finally { await fresh.close(); await page.bringToFront() }
    } finally { fs.rmSync(dir, { recursive: true }) }
  }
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
  await load('blank.docx', [])
  await exec('load_document', { authorName: 'Test' }) // an author update must not replace the document generation
  await pause(1000)
  await exec('ui_command', { name: 'select_all' })
  await exec('replace_selection', { text: LINES.join('\n') + '\n' })
  await exec('insert_table', { rows: ROWS })
  const cellTexts = async () => JSON.stringify(await exec('table_read', { tableIndex: 0, index: 0 }))
  const track = on => exec('set_track_changes', { enabled: on, on })
  const inside = await locate('bbbb2222'), outside = await locate('cccc3333'), first = await locate('aaaa1111')
  const word = await locate('charlie'), start = await locate('bravo'), foxtrot = await locate('foxtrot')
  const undoTo = async (read, base) => { for (let i = 0; i < 130 && await read() !== base; i++) await exec('undo'); assert.equal(await read(), base, 'undo brings the text back') }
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

  // ---- the click reaches the engine late, or never, while a word is selected
  const toQt = o => page.evaluate(o => Object.assign(window.__toQt, { late: 0, drop: false }, o), o)
  const mark = async () => { // 'yjay' at the end of the line, selected with the keyboard; returns a point on it
    await click(word); await settle(); await exec('ui_command', { name: 'line_end' })
    await page.keyboard.type(' yjay', { delay: 60 }); await settle()
    const at = await locate('yjay')
    await exec('ui_command', { name: 'line_end' })
    await page.keyboard.down('Shift'); for (let i = 0; i < 4; i++) await page.keyboard.press('ArrowLeft'); await page.keyboard.up('Shift'); await settle()
    assert.equal((await state()).text, 'yjay', 'the word is selected')
    return at
  }
  const marked = text.replace(LINES[1], LINES[1] + ' yjay')
  const release = () => page.mouse.up().catch(() => {})
  restore = async () => { await toQt({}); await track(false); await exec('debug_same', { on: false }); await release(); await settle(); await click(foxtrot); await settle(); await undoTo(body, text) }
  await check('the test holds the mouse back in front of the engine', async () => {
    assert.ok((await toQt({})).listeners >= 2)
  })
  for (const late of [300, 600, 1500]) for (const onWord of [true, false]) {
    await check(`a click that arrives ${late} ms late, ${onWord ? 'on the selected word' : 'elsewhere'}: typing waits for it`, async () => {
      const at = await mark(); await settle()
      assert.equal((await state()).text, 'yjay')
      await toQt({ late }); await click(onWord ? at : foxtrot); await page.keyboard.type('zjaz', { delay: 20 }); await pause(late + 300); await toQt({}); await settle()
      const now = await body()
      assert.equal(now.replace('zjaz', ''), marked, now); assert.match(now, onWord ? /yj?a?y?zjaz/ : /foxt[a-z]*zjaz/)
      await undoTo(body, text)
    })
  }
  await check('a click on the selected word that waited behind keys clears the selection', async () => {
    const at = await mark(); await settle(); await page.keyboard.press('ArrowRight'); await settle()
    await busy(2500)
    await page.keyboard.down('Shift'); for (let i = 0; i < 4; i++) await page.keyboard.press('ArrowLeft'); await page.keyboard.up('Shift')
    await click(at); await page.keyboard.type('zjaz', { delay: 20 }); await settle()
    const now = await body()
    assert.equal(now.replace('zjaz', ''), marked, now); await undoTo(body, text)
  })
  await check('a click that never arrives: nothing is written and the command says so; the next click works', async () => {
    const at = await mark(); await settle()
    await toQt({ drop: true }); await click(at); await page.keyboard.type('zjaz', { delay: 20 })
    const r = await exec('insert_at_cursor', { text: 'q' })
    assert.equal(r.code, 'INPUT_NOT_TAKEN'); await settle(); assert.equal(await body(), marked)
    await page.keyboard.type('zz', { delay: 20 }); await settle(); assert.equal(await body(), marked, 'still nothing')
    await toQt({}); await click(foxtrot); await page.keyboard.type('zjaz', { delay: 20 }); await settle()
    const now = await body()
    assert.equal(now.replace('zjaz', ''), marked); assert.match(now, /foxt[a-z]*zjaz/); await undoTo(body, text)
  })
  await check('button released outside the window while the press waits: the next click and typing work', async () => {
    await click(foxtrot); await settle(); await busy(1500); await page.keyboard.press('ArrowLeft')
    const mouse = (type, at, buttons) => cdp.send('Input.dispatchMouseEvent', { type, x: at.x, y: at.y, button: type === 'mouseMoved' ? 'none' : 'left', buttons, clickCount: type === 'mouseMoved' ? 0 : 1 })
    await mouse('mousePressed', start, 1); await mouse('mouseMoved', { x: start.x + 30, y: start.y }, 1)
    await mouse('mouseMoved', { x: start.x + 60, y: start.y + 60 }, 0); await settle()
    await click(word); await page.keyboard.type('zjaz', { delay: 20 }); await settle()
    const now = await body()
    assert.equal(now.replace('zjaz', ''), text, now); assert.match(now, /cha?r?l?i?e?[a-z]*zjaz/); await undoTo(body, text)
  })
  // ---- typed between press and release, or handed over before a click that was made first (dev-board#3203)
  const told = () => page.evaluate(() => {
    if (!window.__told) { window.__told = []; window.addEventListener('message', e => { if (/^(input-error|typed-early|typed-short|click-lost)$/.test(e.data?.type)) window.__told.push(e.data.type + ':' + (e.data.text || '')) }) }
    return window.__told.splice(0)
  })
  await told()
  for (const firstLost of [true, false]) await check('two distant clicks 250 ms apart, only the ' + (firstLost ? 'second' : 'first') + ' arrives', async () => {
    await mark(); await told()
    await toQt({ drop: firstLost }); await click(word); await pause(250)
    await toQt({ drop: !firstLost }); await click(foxtrot)
    await page.keyboard.type('zjaz', { delay: 20 }); await pause(3000); await settle()
    await toQt({})
    const now = await body(), notices = await told()
    if (firstLost) {
      assert.equal(now.replace('zjaz', ''), marked); assert.match(now, /foxt[a-z]*zjaz/)
      assert.deepEqual(notices, [])
    } else {
      assert.equal(now, marked); assert.match(notices.join(), /input-error/)
      await click(foxtrot); await settle() // undo is also held until a click arrives
    }
    await undoTo(body, text)
  })
  const word4 = async (at, where) => { const now = await body(); assert.equal(now.replace('zjaz', ''), marked, now); assert.match(now, where); await undoTo(body, text) }
  for (const ms of [0, 1500]) await check('pressed, typed, released 300 ms later: nothing selected is overwritten' + (ms ? ', the press waited behind a key' : ''), async () => {
    const at = await mark()
    if (ms) { await page.keyboard.press('ArrowRight'); await settle(); await busy(ms); await page.keyboard.down('Shift'); for (let i = 0; i < 4; i++) await page.keyboard.press('ArrowLeft'); await page.keyboard.up('Shift') }
    await page.mouse.move(at.x, at.y); await page.mouse.down(); await page.keyboard.type('zj', { delay: 8 }); await pause(ms + 300)
    await page.keyboard.type('a', { delay: 8 }); await page.mouse.up(); await page.keyboard.type('z'); await settle()
    await word4(at, /y?j?a?y?zjaz/)
  })
  await check('an ordinary click with the first letter between its press and its release: nothing selected is overwritten', async () => {
    for (let i = 0; i < 6; i++) { // on the selected word Writer lets go of the selection only at the release
      const word = await mark(), at = i % 2 ? foxtrot : word; await page.mouse.move(at.x, at.y); await page.evaluate(() => { window.__order = [] })
      await Promise.all([page.mouse.down(), page.keyboard.down('z'), page.mouse.up(), page.keyboard.up('z')])
      await page.keyboard.type('jaz', { delay: 8 }); await settle()
      const o = (await page.evaluate(() => window.__order)).slice(0, 3)
      assert.deepEqual(o.map(e => e[0]), ['mousedown', 'keydown', 'mouseup'], JSON.stringify(o)); assert.ok(o[2][1] - o[0][1] < 100, JSON.stringify(o))
      await word4(word, i % 2 ? /foxt[a-z]*zjaz/ : /y?j?a?y?zjaz/)
    }
  })
  await check('the button stays down while typing: refused and named after the limit, the selection stays', async () => {
    const at = await mark(); await told()
    await page.mouse.move(foxtrot.x, foxtrot.y); await page.mouse.down(); await page.keyboard.type('zj', { delay: 8 }); await pause(5600)
    const said = await told(); await page.mouse.up(); await settle()
    assert.equal(await body(), marked); assert.match(said.join(), /input-error/)
    await click(foxtrot); await page.keyboard.type('zjaz', { delay: 8 }); await settle(); await word4(at, /foxt[a-z]*zjaz/)
  })
  await check('Writer reports the click and the selection is the same as before: the keys are refused, not written over it', async () => {
    const at = await mark(); assert.equal((await exec('debug_same', { on: true })).success, true); await told()
    await click(at); await page.keyboard.type('z'); await pause(2800)
    const said = await told(); await settle(); assert.equal(await body(), marked); assert.match(said.join(), /input-error/)
    await exec('debug_same', { on: false }); await click(foxtrot); await page.keyboard.type('zjaz', { delay: 8 }); await settle(); await word4(at, /foxt[a-z]*zjaz/)
  })
  // The browser takes the time of a mouse event from here, as it does from the system.
  const stamped = async (at, before, clickCount = 1) => {
    const timestamp = Date.now() / 1000 - before / 1000
    for (const [type, buttons] of [['mousePressed', 1], ['mouseReleased', 0]]) await cdp.send('Input.dispatchMouseEvent', { type, x: at.x, y: at.y, button: 'left', buttons, clickCount, timestamp })
  }
  const order = () => page.evaluate(() => { const o = window.__order || []; window.__order = []; return o })
  const swapped = async () => { const o = await order(), down = o.findIndex(e => e[0] === 'mousedown'); assert.ok(down > 0 && o.slice(0, down).every(e => e[1] > o[down][1]), 'made first, handed over last: ' + JSON.stringify(o)) }
  for (const keys of ['z', 'zja']) await check(`clicked first, but "${keys}" is handed over before the click: it goes behind the click`, async () => {
    const at = await mark(); await order()
    await page.keyboard.type(keys); await stamped(foxtrot, 400); await swapped(); await page.keyboard.type('zjaz'.slice(keys.length)); await settle()
    await word4(at, /foxt[a-z]*zjaz/)
  })
  await check('two clicks handed over after the first letter: a double click still replaces the word, two places still means the second', async () => {
    for (const [double, gap] of [[true, 0], [true, 40], [false, 0], [false, 40]]) {
      const at = await mark(), on = { x: at.x - 8, y: at.y }; await click(foxtrot); await settle(); await pause(700); await told(); await order()
      await page.keyboard.type('z'); await stamped(on, double ? 400 : 900); if (gap) await pause(gap)
      await stamped(double ? on : foxtrot, double ? 250 : 200, double ? 2 : 1); await swapped(); await page.keyboard.type('jaz', { delay: 8 }); await settle()
      const now = await body(), why = JSON.stringify({ double, gap, now })
      if (double) assert.equal(now, marked.replace('yjay', 'zjaz'), why)
      else { assert.equal(now.replace('zjaz', ''), marked, why); assert.match(now, /foxt[a-z]*zjaz/, why) }
      assert.deepEqual(await told(), [], why); await undoTo(body, text)
    }
  })
  await check('the same with nothing selected, and with tracked changes on', async () => {
    for (const on of [false, true]) {
      if (on) { await mark(); await track(true) } else { await click(word); await settle(); await exec('ui_command', { name: 'line_end' }); await settle() }
      const was = await body(); await order()
      await page.keyboard.type('zj'); await stamped(foxtrot, 400); await swapped(); await page.keyboard.type('az'); await settle()
      const now = await body(); await track(false)
      assert.equal(now.replace('zjaz', ''), was, now); assert.match(now, /foxt[a-z]*zjaz/); await undoTo(body, text)
    }
  })
  await check('typed first over the selected word, then clicked elsewhere: the replacement stays', async () => {
    for (const ms of [0, 1500]) {
      await mark(); await order(); await told(); if (ms) await busy(ms)
      await page.keyboard.type('z'); await pause(30); await click(foxtrot); await page.keyboard.type('q'); await settle()
      const o = await order(); assert.ok(o[0][0] === 'keydown' && o[0][1] < o[1][1], JSON.stringify(o))
      const now = await body()
      assert.equal(now.replace('q', ''), marked.replace('yjay', 'z'), now); assert.match(now, /foxt[a-z]*q/); assert.deepEqual(await told(), []); await undoTo(body, text)
    }
  })
  await check('one change undone: the word it replaced is selected again, and typing replaces it', async () => {
    await mark(); await told()
    await page.keyboard.type('q'); await settle(); assert.equal(await body(), marked.replace('yjay', 'q'))
    await exec('undo'); await settle(); assert.equal(await body(), marked); assert.equal((await state()).text, 'yjay', 'selected again')
    await page.keyboard.type('zjaz', { delay: 8 }); await settle()
    assert.equal(await body(), marked.replace('yjay', 'zjaz')); assert.deepEqual(await told(), []); await undoTo(body, text)
  })
  await check('a real double click, then typing: the word is replaced as always, and nothing is said', async () => {
    for (const [selected, gap, ms] of [[false, 120, 0], [false, 380, 0], [true, 120, 0], [false, 120, 1500]]) {
      const at = await mark(), on = { x: at.x - 8, y: at.y }
      if (!selected) { await click(foxtrot); await settle() }
      await pause(700); await told(); if (ms) await busy(ms)
      await click(on); await pause(gap); await click(on, { clickCount: 2 }); await page.keyboard.type('zjaz', { delay: 8 }); await settle()
      const now = await body(), why = JSON.stringify({ selected, gap, ms, now })
      assert.equal(now, marked.replace('yjay', 'zjaz'), why); assert.deepEqual(await told(), [], why); await undoTo(body, text)
    }
  })
  // ---- did everything typed get into the document? (dev-board#3203)
  const WORDS = 'able bake cave dune east fern gulf hill iron jade kite lamp moon nest oval pine quay rose sand tide'.split(' ')
  for (const where of ['page', 'engine']) await check(`twenty words typed, two get into the document, lost in the ${where}: the user is told`, async () => {
    await click(foxtrot); await settle(); await told()
    if (where === 'engine') await exec('debug_keep', { n: 10 })
    else await page.evaluate(() => { let n = 0; window.addEventListener('input', window.__eat = e => { if (++n > 10) e.stopImmediatePropagation() }, true) })
    try { await page.keyboard.type(WORDS.join(' ') + ' ', { delay: 15 }); await pause(1500); await settle() }
    finally { await exec('debug_keep', { n: null }); await page.evaluate(() => window.__eat && window.removeEventListener('input', window.__eat, true)) }
    const now = await body(), says = await told()
    assert.equal(now.replace('able bake ', ''), text, 'two words are in: ' + now)
    assert.equal(says.length, 1, 'told once: ' + JSON.stringify(says))
    assert.ok(says[0].includes(WORDS.slice(2).join(' ')), says[0]); assert.match(says[0], where === 'page' ? /^input-error:/ : /^typed-short:/)
    await undoTo(body, text)
  })
  const ime = async t => { await cdp.send('Input.imeSetComposition', { text: 'pinyin', selectionStart: 6, selectionEnd: 6 }); await pause(60); await cdp.send('Input.insertText', { text: t }) }
  const keys = t => page.keyboard.type(t, { delay: 12 }), press = async (k, n = 1) => { for (let i = 0; i < n; i++) await page.keyboard.press(k) }
  for (const on of [false, true]) for (const [name, act, want] of [
    ['typed over a double-clicked word', async () => { await click(word, { count: 2, delay: 30 }); await keys('zjaz') }, LINES[1].replace('charlie', 'zjaz')],
    ['Backspace and Delete between the letters', async () => { await keys('abcd'); await press('Backspace', 2); await keys('ef'); await press('Delete', 2); await keys('gh'); await press('Backspace', 5) }, null],
    ['an input method, full-width marks, an emoji, letters with marks', async () => { await ime('\u4e2d\u6587'); await ime('\u8f93\u5165'); for (const t of ['\uff0c', '\ud83d\ude00', 'e\u0301', '\u0e01\u0e33', '\u0915\u094d\u0937']) await cdp.send('Input.insertText', { text: t }); await keys('ok') }, null],
    ['what other programs correct by themselves', async () => { await keys('teh (c) 1/2 "q" -- i dont ') }, 'teh (c) 1/2 "q" -- i dont '],
    ['undo and redo right after typing', async () => { await keys('abcdef'); await press('ArrowLeft'); await exec('undo'); await keys('gh'); await exec('undo'); await exec('redo'); await keys('ij') }, null],
    ['paste over a selection and between letters', async () => { await keys('ab'); await page.keyboard.down('Meta'); await press('KeyV'); await page.keyboard.up('Meta'); await keys('cd'); await page.keyboard.down('Shift'); await press('ArrowLeft', 2); await page.keyboard.up('Shift'); await page.keyboard.down('Meta'); await press('KeyV'); await page.keyboard.up('Meta'); await keys('ef') }, null],
    ['Enter and Tab', async () => { await keys('ab'); await press('Enter'); await keys('cd'); await press('Tab'); await keys('ef'); await press('Enter', 2); await keys('gh') }, null],
    ['the selected word typed over, twice', async () => { await keys('one'); await page.keyboard.down('Shift'); await press('ArrowLeft', 3); await page.keyboard.up('Shift'); await keys('two'); await pause(1200); await page.keyboard.down('Shift'); await press('ArrowLeft', 3); await page.keyboard.up('Shift'); await keys('x') }, null],
    ['in a table cell, then in the text', async () => { await click(inside); await keys('ab'); await click(word); await keys('cd') }, null],
    ['the other views of the changes', async () => { for (const mode of ['final', 'margin', 'all']) { await keys('ab'); await exec('set_revision_view', { mode }); await keys('cd') } }, null],
  ]) await check('all of it arrives and nothing is said: ' + name + (on ? ', with tracked changes' : ''), async () => {
    await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { readText: async () => 'pasted words', read: async () => { throw new Error('text only') }, writeText: async () => {} } }))
    await click(foxtrot); await settle(); await track(on); await told()
    await act(); await pause(1300); await settle()
    const now = await body(), says = await told(); await track(false)
    assert.notEqual(now, text, 'something was written'); if (want && !on) assert.ok(now.includes(want), now)
    assert.deepEqual(says, []); await undoTo(body, text)
  })
  // A row added while changes are tracked holds a mark of the engine's own that counts no more when text is typed there.
  for (const keep of [null, 3]) await check('a row added with Tab while changes are tracked, then typed in: ' + (keep ? 'three of seven letters arrive, the user is told' : 'nothing is said'), async () => {
    await click(outside); await page.keyboard.press('End'); await page.keyboard.press('Tab'); await settle()
    const before = await cellTexts()
    try {
      await track(true); await page.keyboard.press('Tab'); await settle(); await told()
      assert.notEqual(await cellTexts(), before, 'a row was added')
      if (keep) await exec('debug_keep', { n: keep })
      await page.keyboard.type('new row', { delay: 30 }); await pause(1500); await settle()
      const says = await told(), now = await cellTexts()
      if (keep) { assert.equal(says.length, 1, JSON.stringify(says)); assert.match(says[0], /^typed-short:/) }
      else { assert.match(now, /new row/); assert.deepEqual(says, []) }
    } finally { await exec('debug_keep', { n: null }); await track(false); await undoTo(cellTexts, before) }
  })
  await check('six cells marked, clicked, and the letters handed over first: every cell keeps its text', async () => {
    const was = await cellTexts()
    for (const on of [false, true]) for (const before of [400, 0]) {
      await place(outside); await page.keyboard.down('Shift'); await page.keyboard.press('ArrowUp'); await pause(80); await page.keyboard.press('ArrowUp'); await pause(80); await page.keyboard.press('ArrowLeft'); await page.keyboard.up('Shift'); await settle()
      const range = (await state()).range || ''; assert.match(range, /^(A2:B4|B4:A2)$/, 'six cells: ' + range)
      await track(on); await order()
      if (before) { await page.keyboard.type('zj'); await stamped(first, before); await swapped(); await page.keyboard.type('az') }
      else { await page.mouse.move(first.x, first.y); await page.mouse.down(); await page.keyboard.type('zj', { delay: 8 }); await page.mouse.up(); await page.keyboard.type('az') }
      await settle(); await track(false)
      const after = await cellTexts(); assert.equal(after.replace('zjaz', ''), was, after); assert.match(after, /a[a1]*zjaz[a1]*/); await undoTo(cellTexts, was)
    }
  })
  // The host page hands over a letter that landed beside the document, with the wall clock time of the key and of its own last press.
  await check('the first letter landed on the page around the document: in its place, or named, never over the selection', async () => {
    const letter = (text, ago, press) => page.evaluate((text, ago, press) => window.postMessage({ __lo: 'lo-relay', type: 'host-key', documentGeneration: window.generation, key: text, text, at: Date.now() - ago, press: press ? Date.now() - press : 0 }, location.origin), text, ago, press)
    const at = await mark(); await letter('z', 20, 300) // the click is on its way
    await pause(60); assert.equal(await body(), marked, 'waits for the click')
    await stamped(foxtrot, 150); await page.keyboard.type('jaz', { delay: 8 }); await settle(); await word4(at, /foxt[a-z]*zjaz/)
    const again = await mark(); await stamped(foxtrot, 200); await page.keyboard.type('jaz'); await letter('z', 120, 400); await settle(); await word4(again, /foxt[a-z]*zjaz/)
    await mark(); await told(); await letter('z', 20, 100); await pause(1500); await settle()
    assert.equal(await body(), marked); assert.match((await told()).join(), /input-error:z/); await click(foxtrot); await settle(); await undoTo(body, text)
  })
  // The same when it landed on a control over there (the file list, a button, a box). Asked first: whose key is it? press: that control was clicked.
  const ask = (key, { ago = 20, press = 300, box = false } = {}) => page.evaluate((key, ago, press, box) => {
    const n = window.__asked = (window.__asked || 0) + 1, text = key.length === 1 ? key : ''
    if (!window.__owners) { window.__owners = {}; window.addEventListener('message', e => { if (e.data?.type === 'host-key-owner') window.__owners[e.data.ask] = e.data }) }
    window.postMessage({ __lo: 'lo-relay', type: 'host-key', documentGeneration: window.generation, ask: n, at: Date.now() - ago, press: Date.now() - press, focus: 0, box, ...(box ? {} : { key, text }) }, location.origin)
    return n
  }, key, ago, press, box)
  const owner = n => page.evaluate(async n => { for (let i = 0; i < 60 && !window.__owners[n]; i++) await new Promise(r => setTimeout(r, 50)); const { written, lost } = window.__owners[n] || {}; return { written: !!written, lost: !!lost, answered: !!window.__owners[n] } }, n)
  await check('the first letter landed on a control of the workbench, the document was clicked before it: in its place', async () => {
    for (const gap of [50, 150, 400]) {
      const at = await mark(); await told(); const n = await ask('z'); await pause(gap); assert.equal(await body(), marked, 'waits for the click')
      await stamped(foxtrot, gap + 120); await page.keyboard.type('jaz', { delay: 8 }); assert.deepEqual(await owner(n), { written: true, lost: false, answered: true }); await settle()
      assert.deepEqual(await told(), []); await word4(at, /foxt[a-z]*zjaz/)
    }
  })
  await check('the letter went into a box over there: named, not written as well; no click on the document: nothing is said', async () => {
    await mark(); await told(); const n = await ask('z', { box: true }); await pause(150); await stamped(foxtrot, 270); assert.deepEqual(await owner(n), { written: false, lost: true, answered: true })
    await settle(); assert.equal(await body(), marked)
    for (const key of ['z', 'Delete', 'Enter']) assert.deepEqual(await owner(await ask(key, { press: 100 })), { written: false, lost: false, answered: true }, key)
    await settle(); assert.equal(await body(), marked); assert.deepEqual(await told(), []); await click(foxtrot); await settle(); await undoTo(body, text)
  })
  // Closing a tab, saving: the answer may say "all done" only when the letters behind the click are in.
  const closing = () => page.evaluate(() => window.__loExecutor.executeCommand('get_doc_kind', { settle: true, endTextEdit: true }))
  for (const [what, held, late] of [['the click is 600 ms late', () => toQt({ late: 600 }), 600], ['the engine is busy', () => busy(800), 800], ['the engine is busy for long', () => busy(4000), 4000], ['the click never comes', () => toQt({ drop: true }), 0]]) {
    await check(`clicked, typed, closed at once, ${what}: in the document, or not "done"`, async () => {
      await mark(); await told(); await held(); await click(foxtrot); await page.keyboard.type('zjaz', { delay: 5 })
      const r = await closing(), at = await body(); await toQt({}); console.log('  settled ' + r.settled + ', in: ' + at.includes('zjaz'))
      if (r.settled) assert.ok(at.includes('zjaz') && r.changed !== false, JSON.stringify(r)); else assert.equal(r.settled, false)
      if (late && late < 1000) assert.equal(r.settled, true, 'waits for a short delay: ' + JSON.stringify(r))
      await pause(late + 2200); await settle(); const now = await body()
      if (late) { assert.equal(now.replace('zjaz', ''), marked, now); assert.match(now, /foxt[a-z]*zjaz/) } else { assert.equal(now, marked); assert.match((await told()).join(), /input-error/) }
      await click(foxtrot); await settle(); await undoTo(body, text)
    })
  }
  // The engine says which points it reports clicks for. Wrongly saying yes would refuse typing after a click there.
  const hits = async (points, sure) => {
    const c = await page.evaluate(() => { const r = document.getElementById('qtcanvas').getBoundingClientRect(); return { x: r.left, y: r.top, w: r.width, h: r.height } })
    const out = []
    for (const [fx, fy] of points) {
      const n = (await state()).releases, p = { x: fx, y: fy * c.h / c.w, h: c.h / c.w }
      const r = await exec('get_click_seen', { count: n + 1, points: [p] })
      await page.mouse.click(c.x + c.w * fx, c.y + c.h * fy); await pause(250); await page.evaluate(() => window.__loExecutor.whenIdle())
      const came = (await state()).releases - n
      out.push({ at: fx + ',' + fy, says: r.missing, came })
    }
    console.log('  hits ' + out.map(o => `${o.at}:${o.says}/${o.came}`).join(' '))
    assert.deepEqual(out.filter(o => o.says > 0 && !o.came), [], 'says it reports, but did not')
    for (const at of sure) assert.equal(out.find(o => o.at === at).says, 1, 'not recognised: ' + at)
  }
  const GRID = [0.01, 0.1, 0.3, 0.5, 0.7, 0.9, 0.995].flatMap(x => [0.01, 0.2, 0.5, 0.8, 0.99].map(y => [x, y]))
  await check('Word: the engine knows which clicks it reports', async () => { await hits(GRID, ['0.5,0.2', '0.5,0.5']); await exec('ui_command', { name: 'page_up' }); await settle() })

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
  // The engine keeps its old character count while the file is as it was saved: after an undo back to there, and after a save.
  for (const [how, back] of [['undone', () => undoTo(body, text)], ['deleted and saved', async () => { await page.keyboard.press('Backspace'); await page.keyboard.press('Backspace'); await settle(); await exec('export_document', { name: 'u.docx', saveSnapshotId: 7 }) }]]) {
    for (const keep of [null, 2]) await check(`typed, ${how}, typed somewhere else: ` + (keep ? 'two of four letters arrive, the user is told' : 'nothing is said, and undo brings the saved state back'), async () => {
      await reopen('u.docx'); await settle(); await click(foxtrot); await settle(); await told()
      await page.keyboard.type('hw', { delay: 60 }); await pause(1300); await settle(); await back(); await settle()
      const was = await state(); assert.equal(was.modified, false, 'the file is as it was saved'); assert.equal(was.body, text)
      await click(word); await settle(); if (keep) await exec('debug_keep', { n: keep })
      try { await page.keyboard.type('nnmm', { delay: 60 }); await pause(1500); await settle() } finally { await exec('debug_keep', { n: null }) }
      const now = await body(), says = await told(); await exec('undo'); await undoTo(body, text); await settle()
      assert.equal(now.replace(keep ? 'nn' : 'nnmm', ''), text, now)
      if (keep) { assert.equal(says.length, 1, JSON.stringify(says)); assert.match(says[0], /^typed-short:/) }
      else { assert.deepEqual(says, []); assert.equal((await state()).modified, false) }
    })
  }
  // ---- the engine's own right-button menu takes the click that closes it
  // next to the menu: typed where that click was made; on an item: typed where the caret is, and nobody is told anything
  const RIGHT = [['in the text, the text above clicked', foxtrot, word, /ch[a-z]*nnmm[a-z]*|nnmmcharlie/, 0], ['in a cell, the cell right above clicked', inside, first, /a[a1]*nnmm[a1]*/, 1],
    ['in the text, an item clicked', foxtrot, { x: foxtrot.x + 50, y: foxtrot.y + 70 }, /f[a-z]*nnmm[a-z]*/, 0], ['in a cell, an item clicked', inside, { x: inside.x + 50, y: inside.y + 170 }, /b[b2]*nnmm[b2]*/, 1]]
  for (const [name, right, at, typed, cell] of RIGHT) await check('right-button menu of the engine: ' + name, async () => {
    const both = async () => JSON.stringify([await body(), await cellTexts()]), was = await both()
    await click(start); await settle(); await told()
    await click(right, { button: 'right' }); await pause(700); await click(at); await page.keyboard.type('nnmm', { delay: 60 }); await pause(3000); await settle()
    const now = await both(), notices = await told()
    await page.keyboard.press('Escape'); await settle(); await undoTo(both, was)
    assert.equal(now.replaceAll('nnmm', ''), was, 'the four letters are together and nothing else changed: ' + now)
    assert.match(JSON.parse(now)[cell], typed); assert.deepEqual(notices, [])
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

  await check('the number of keys the engine took, and counting the text does not change the document', async () => {
    const n = async () => (await exec('get_doc_kind', { keys: true })).keys.n
    await told()
    await click(await locate('foxtrot')); await settle(); const was = await body(), from = await n()
    await page.keyboard.type('abcde', { delay: 30 }); await page.keyboard.press('Backspace'); await settle()
    assert.equal(await n() - from, 6); await undoTo(body, was)
    assert.equal((await exec('debug_count_field')).success, true); await settle()
    const bytes = await page.evaluate(async () => Array.from((await window.__loExecutor.executeCommand('export_document', { name: 'count.docx' })).bytes))
    await load('count.docx', bytes); await pause(3500)
    const before = await exec('get_doc_kind', { settle: true, endTextEdit: false })
    assert.equal(before.changed, false, JSON.stringify(before))
    await click(await locate('charlie')); await page.keyboard.type('ab', { delay: 30 }); await pause(1500); await settle()
    assert.equal((await exec('get_doc_kind', { settle: true, endTextEdit: false })).changed, true); assert.deepEqual(await told(), [])
  })

  // ---- a click behind a command that scrolls: under the same point of the screen there is something else by then. It is not
  // made there, the user is told. When nothing scrolled it is made as always.
  const scrolls = async (kind, { keyword, at, keys, read, top, cases = {} }) => {
    await check(kind + ': reading what is on the screen costs next to nothing', async () => {
      const r = await exec('debug_view', { n: 300 }); console.log(`  ${kind}: ${r.ms.toFixed(3)} ms, "${r.v}"`)
      assert.ok(r.v, 'it can be read'); assert.ok(r.ms < 1, String(r.ms))
    })
    const find = () => exec('find_navigate', { keyword, direction: 'next' })
    const all = { 'a search that goes elsewhere': [top, find, false], 'a search that stays there': [async () => { await top(); await find() }, find, true], ...cases }
    for (const [name, [before, command, lands]] of Object.entries(all)) await check(`${kind}, clicked behind ${name}: ` + (lands ? 'typed there' : 'nothing is written, the user is told'), async () => {
      await before(); await settle(); const was = await read(), view = (await exec('debug_view', { n: 1 })).v; await told()
      const done = page.evaluate(ms => { window.__loExecutor.executeCommand('debug_busy', { ms }) }, 900)
      await pause(100); const ran = command(); await pause(100); await click(at); await page.keyboard.type(keys, { delay: 40 }); await done; await pause(2500)
      const says = await told(), scrolled = (await exec('debug_view', { n: 1 })).v !== view
      if (kind === 'Excel') await page.keyboard.press('Enter')
      await settle(); const now = await read()
      if (now !== was) for (let i = 0; i < 20 && await read() !== was; i++) await exec('undo')
      assert.equal(scrolled, !lands, 'the test scrolls when it should: ' + view + ' ' + JSON.stringify(await ran))
      if (lands) { assert.ok(now.includes(keys), 'typed'); assert.deepEqual(says, []) }
      else { assert.equal(now, name.startsWith('undo') ? now.replace(keys, '') : was, 'nothing is written'); assert.ok(!now.includes(keys)); assert.ok(says.map(s => s.split(':')[1]).join('').includes(keys[0]) && says.some(s => /^click-lost/.test(s)), JSON.stringify(says)) }
    })
  }
  restore = async () => { await toQt({}); await settle() }
  await check('Word: a very late first click cannot confirm a missing second click', async () => {
    await track(false); await exec('ui_command', { name: 'select_all' })
    await exec('replace_selection', { text: LINES.join('\n') }); await settle()
    const from = await locate('charlie'), to = await locate('foxtrot')
    const before = await body()
    await told(); await toQt({ late: 2650 }); await click(from); await pause(250)
    await toQt({ drop: true }); await click(to); await page.keyboard.type('zjaz', { delay: 20 })
    await pause(5200); await toQt({})
    const after = await body(), notices = await told()
    console.log('late first click', after, notices)
    await click(to); await settle()
    assert.equal(after, before)
    assert.deepEqual(notices, Array.from('zjaz', k => 'input-error:' + k))
    assert.equal(await reopenDisk('late.docx', async run => (await run('debug_state')).body), before)
  })
  await check('Word: after a lost click the next press owns the first letter through disk reopen', async () => {
    await track(false); await exec('ui_command', { name: 'select_all' })
    await exec('replace_selection', { text: LINES.join('\n') }); await settle()
    const from = await locate('charlie'), to = await locate('foxtrot')
    await click(from); await settle()
    const before = await body()
    await toQt({ drop: true }); await click(from); await pause(2600); await toQt({}); await told()
    await page.mouse.move(to.x, to.y); await page.mouse.down(); await pause(25)
    await page.keyboard.press('z'); await pause(25); await page.mouse.up(); await pause(25)
    await page.keyboard.type('jaz', { delay: 30 }); await pause(1500); await settle()
    const after = await body(), notices = await told()
    console.log('Word after next press', after.split('\n')[2], notices)
    assert.equal(after.replace('zjaz', ''), before); assert.match(after.split('\n')[2], /foxt[a-z]*zjaz/)
    assert.deepEqual(notices, [])
    assert.equal(await reopenDisk('after-click.docx', async run => (await run('debug_state')).body), after)
  })
  await exec('ui_command', { name: 'select_all' }); await settle()
  await exec('replace_selection', { text: Array.from({ length: 160 }, (_, i) => i === 1 ? 'topword in the second line' : i === 150 ? 'farword in a line far below' : `line ${i} with a few words in it`).join('\n') }); await settle()
  const top = async () => { await exec('find_navigate', { keyword: 'topword', direction: 'next' }); await settle() }
  await top(); const low = { x: word.x, y: word.y + 150 }
  await scrolls('Word', { keyword: 'farword', at: low, keys: 'nnmm', read: body, top, cases: {
    'undo of something far away': [async () => { await exec('find_navigate', { keyword: 'farword', direction: 'next' }); await settle(); await page.keyboard.press('ArrowRight'); await page.keyboard.type('qq'); await settle(); await top() }, () => exec('undo'), false],
  } })

  const E = fileURLToPath(new URL('../../../scripts/eval/fixtures/', import.meta.url))
  // ---- Excel
  restore = async () => { await toQt({}); await track(false); await release(); await settle() }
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
  await check('Excel: a click that arrives late or never, several cells selected', async () => {
    await click(p2); await settle(); const to = (await state()).active
    const was = await range('A1:J40')
    for (const late of [600, 0]) {
      await click(p1); await settle(); await shiftUp(2); await settle()
      await toQt(late ? { late } : { drop: true }); await click(p2); await page.keyboard.type('77', { delay: 20 }); await page.keyboard.press('Enter')
      await pause(late + 300); await toQt({}); await settle()
      if (!late) { assert.equal(await range('A1:J40'), was, 'nothing written'); continue }
      assert.match(JSON.stringify(await exec('sheet_read_range', { range: to })), /77/, 'typed in the clicked cell ' + to)
      await undoTo(() => range('A1:J40'), was)
    }
    await click(p2); await settle()
  })
  await check('Excel: clicked first, the digits handed over first: they go in the clicked cell', async () => {
    await click(p2); await settle(); const to = (await state()).active, was = await range('A1:J40')
    for (const before of [400, 0]) {
      await click(p1); await settle(); await shiftUp(2); await settle(); await order()
      if (before) { await page.keyboard.type('77'); await stamped(p2, before); await swapped(); await page.keyboard.type('8') }
      else { await page.mouse.move(p2.x, p2.y); await page.mouse.down(); await page.keyboard.type('77', { delay: 8 }); await page.mouse.up(); await page.keyboard.type('8') }
      await page.keyboard.press('Enter'); await settle()
      assert.match(JSON.stringify(await exec('sheet_read_range', { range: to })), /778/, 'typed in the clicked cell ' + to)
      await undoTo(() => range('A1:J40'), was)
    }
  })
  await check('Excel: a digit landed on a control of the workbench behind the click: in the clicked cell; closed at once: in, or not "done"', async () => {
    await click(p2); await settle(); const to = (await state()).active, was = await range('A1:J40')
    await click(p1); await settle(); await shiftUp(2); await settle(); await told()
    const n = await ask('7'); await pause(150); await stamped(p2, 270); await page.keyboard.type('78', { delay: 20 }); assert.equal((await owner(n)).written, true)
    await page.keyboard.press('Enter'); await settle(); assert.match(JSON.stringify(await exec('sheet_read_range', { range: to })), /778/); assert.deepEqual(await told(), []); await undoTo(() => range('A1:J40'), was)
    await click(p1); await settle(); await toQt({ late: 600 }); await click(p2); await page.keyboard.type('78', { delay: 5 }); const r = await closing(); await toQt({}); await settle()
    if (r.settled) assert.match(JSON.stringify(await exec('sheet_read_range', { range: to })), /78/, JSON.stringify(r))
    await page.keyboard.press('Enter'); await settle(); await undoTo(() => range('A1:J40'), was)
  })
  await check('Excel: the right-button menu of the engine open, a cell next to it clicked: both digits in that cell', async () => {
    const beside = { x: p1.x - 250, y: p1.y } // the menu lies over the cells above the click
    for (let i = 0; i < 5; i++) {
      await click(beside); await settle(); const to = (await state()).active, was = await range('A1:J40'); await told()
      await click(p1); await settle(); await click(p2, { button: 'right' }); await pause(900); await click(beside); await page.keyboard.type('77', { delay: 60 }); await pause(2500); await page.keyboard.press('Enter'); await settle()
      assert.match(JSON.stringify(await exec('sheet_read_range', { range: to })), /77/, 'typed in the clicked cell ' + to); assert.deepEqual(await told(), []); await undoTo(() => range('A1:J40'), was)
    }
  })
  await check('Excel: the engine knows which clicks it reports', async () => { await hits(GRID, ['0.5,0.5']); await click(p1); await settle() })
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
  restore = async () => { await toQt({}); await settle() }
  await load('far.xlsx', fs.readFileSync(E + 'case-ledger.xlsx')); await settle()
  await exec('sheet_write_cells', { startCell: 'B200', rows: [['farword']] }); await settle()
  await scrolls('Excel', { keyword: 'farword', at: p2, keys: '7788', read: async () => await range('A1:M40') + await range('A195:M245'), top: () => exec('sheet_select_range', { range: 'A1' }) })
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
  const slides = async () => { const out = []; for (let i = 1; i <= 50; i++) { const p = await exec('slide_get_page', { slideNumber: i }); if (!p.success) break; out.push((p.shapes || []).map(s => s.text || '')) } return out }
  const pages = await slides(), last = pages.at(-1).join(' ').match(/[\p{L}\p{N}]{2,}/gu)?.find(w => !pages.slice(0, -1).flat().join(' ').includes(w))
  await check('PPT: a word that is on the last slide only', async () => assert.ok(pages.length > 1 && last, JSON.stringify(pages).slice(0, 300)))
  await scrolls('PPT', { keyword: last, at: p1, keys: 'nnmm', read: async () => { const n = Number.parseInt((await exec('debug_view', { n: 1 })).v), all = await slides(); await exec('slide_goto', { slideNumber: n }); return JSON.stringify(all) }, top: () => exec('slide_goto', { slideNumber: 1 }) })
  await check('PPT: the engine knows which clicks it reports', async () => { await hits(GRID, []) })
  await check('PPT: host key before missed press leaves the old box intact through disk reopen', async () => {
    await load('case-report.pptx', fs.readFileSync(E + 'case-report.pptx')); await settle()
    const title = async (run = exec) => (await run('slide_get_page', { slideNumber: 1 })).shapes.map(s => s.text || '')
    const before = await title()
    const box = await page.evaluate(() => { const r = document.getElementById('qtcanvas').getBoundingClientRect(); return { x: r.left + r.width * 0.45, y: r.top + r.height * 0.35 } })
    await click(box); await pause(400); await page.keyboard.type('INIT', { delay: 30 }); await pause(500); await told()
    // Stand in for a busy host. Its reply comes behind both messages already on the way.
    const holdReply = () => page.evaluate(() => {
      const post = window.postMessage
      window.postMessage = function (msg, ...args) {
        if (msg?.type !== 'check-press') return post.call(window, msg, ...args)
        window.postMessage = post
        window.__pressQuery = msg
      }
    })
    await holdReply(); await page.keyboard.press('w'); await pause(1800)
    assert.deepEqual(await told(), ['input-error:w'], 'no reply: nothing written')
    await page.evaluate(() => window.postMessage({ ...window.__pressQuery, type: 'press-checked', ordered: true, at: 0 }, location.origin))
    await holdReply()
    const wall = await page.evaluate(() => Date.now())
    await pause(60); await page.keyboard.press('m'); await pause(300)
    await page.evaluate(w => window.postMessage({ __lo: 'lo-relay', type: 'host-key', documentGeneration: window.generation, key: 'x', text: 'x', at: w + 30, press: w }, location.origin), wall)
    await pause(200)
    await page.evaluate(w => window.postMessage({ __lo: 'lo-relay', type: 'press-missed', documentGeneration: window.generation, at: w }, location.origin), wall)
    await page.evaluate(() => window.postMessage({ ...window.__pressQuery, type: 'press-checked', ordered: true, at: 0 }, location.origin))
    await pause(120); await page.keyboard.type('ax', { delay: 30 }); await pause(1200)
    await exec('get_doc_kind', { settle: true, endTextEdit: true }); await pause(300)
    const after = await title(), notices = await told()
    console.log('PPT old box', after.find(t => t.includes('INIT')), notices)
    assert.deepEqual(after.map(t => t.replace('INIT', '')), before)
    assert.ok(after.some(t => t.includes('INIT')))
    assert.deepEqual(notices.sort(), ['input-error:a', 'input-error:m', 'input-error:x', 'input-error:x'])
    assert.deepEqual(await reopenDisk('after-mask.pptx', title), after)
  })
} finally { await browser.close(); server.close() }
console.log(`${results.filter(Boolean).length}/${results.length} passed`)
process.exit(!results.length || results.includes(false) ? 1 : 0)
