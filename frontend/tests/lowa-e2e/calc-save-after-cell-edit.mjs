// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Excel text typed in a cell must reach the saved file once the cell is left by a click on another cell or by Enter
// (0.98.0 Windows walk 12-26: type, click another cell, Ctrl+S → saved once, once only on the next save). The host is
// emulated as in ppt-save-after-click-outside.mjs: a save (export_document with saveSnapshotId) clears dirty, a
// 'modified' after that snapshot sets it, Cmd+S / closing the tab / quitting first ask the engine to settle its input
// (get_doc_kind settle, LibreOfficeEditor.flushSave) and export only when dirty. The value is read from
// xl/worksheets/sheet1.xml of the saved bytes. Typing in a cell without leaving it (dev-board#2825): Cmd+S, the retry
// link, closing the tab and quitting ask the settle to commit the open cell (commitCell, as Enter would); autosave does
// not, the worker reports the open cell ('cell-edit') so the bar shows the press-Enter hint instead of saved; while an
// IME composition is open the host sends no commitCell, so no half-typed pinyin reaches the cell. A formula or a cell
// with a validity rule is never committed for the user (Enter could raise a dialog that holds the engine).
// Worker under test: PPT_SAVE_WORKER=<office_thread.js> (default: this tree's source), served in place of dist's.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import zlib from 'node:zlib'
import { preflight, startServer, launchBrowser, loadPuppeteer, openEditor, here } from './_boot.mjs'
import { exportHasLatestInput } from '../../src/utils/savedInputCheck.js'
const TEMPLATE = path.resolve(here, '../../../backend/src/main/resources/new-document/blank-a4.xlsx')
const WORKER = process.env.PPT_SAVE_WORKER || path.resolve(here, '../../src/zetaoffice/public/office_thread.js')
preflight([['blank-a4.xlsx', TEMPLATE], ['office_thread.js', WORKER]])
const ROUNDS = Number(process.env.CALC_SAVE_ROUNDS || 3)
const ONLY = (process.env.CALC_SAVE_CASES || '').split(',').filter(Boolean) // run only these cases (default: all)

const DEBUG = 'debug_save_books() { return { success: true, posts: MOD_POSTS, snapPosts: SNAP_POSTS, cellEdits: CELL_EDITS.slice() }; },\n' +
  'debug_selected_range() { const a = ctrl.getSelection().getRangeAddress(); return { success: true, editing: calcCellEditState(), range: colLetterOf(a.StartColumn) + (a.StartRow + 1) + ":" + colLetterOf(a.EndColumn) + (a.EndRow + 1) }; },'
// Every 'modified' the worker actually sends (all paths: modify listener, end of a batch, reportImpressChange), and how
// many had been sent when the last save snapshot went out: the host's dirty flag is "a modified after the snapshot".
function patchWorker(src) {
  const anchors = ['function post(cmd, data) {', 'const EXEC = {']
  for (const a of anchors) assert.ok(src.includes(a), 'worker anchor missing: ' + a)
  return 'let MOD_POSTS = 0, SNAP_POSTS = 0, CELL_EDITS = [];\n' + src
    .replace(anchors[0], anchors[0] + "\n  if (cmd === 'modified') MOD_POSTS++;\n  if (cmd === 'save-snapshot') SNAP_POSTS = MOD_POSTS;\n  if (cmd === 'cell-edit') CELL_EDITS.push(!!(data && data.editing));")
    .replace(anchors[1], anchors[1] + '\n' + DEBUG)
}
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') return Buffer.from(patchWorker(fs.readFileSync(WORKER, 'utf8')))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_save_books","debug_selected_range"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
const pause = ms => new Promise(r => setTimeout(r, ms))

function zipPart(bytes, want) {
  const b = Buffer.from(bytes)
  let eocd = b.length - 22
  while (eocd >= 0 && b.readUInt32LE(eocd) !== 0x06054b50) eocd--
  assert.ok(eocd >= 0, 'not a zip')
  let p = b.readUInt32LE(eocd + 16)
  for (let i = 0, count = b.readUInt16LE(eocd + 10); i < count; i++) {
    const method = b.readUInt16LE(p + 10), csize = b.readUInt32LE(p + 20)
    const nlen = b.readUInt16LE(p + 28), xlen = b.readUInt16LE(p + 30), clen = b.readUInt16LE(p + 32), local = b.readUInt32LE(p + 42)
    if (b.toString('utf8', p + 46, p + 46 + nlen) === want) {
      const start = local + 30 + b.readUInt16LE(local + 26) + b.readUInt16LE(local + 28)
      const raw = b.subarray(start, start + csize)
      return (method === 0 ? raw : zlib.inflateRawSync(raw)).toString('utf8')
    }
    p += 46 + nlen + xlen + clen
  }
  return null
}
// The value of a cell in the saved sheet: a number as written, a string through the shared strings (or inline).
function cellValue(bytes, ref) {
  const xml = zipPart(bytes, 'xl/worksheets/sheet1.xml')
  assert.ok(xml, 'sheet1.xml not in the file')
  const m = xml.match(new RegExp('<c r="' + ref + '"([^>]*)>([\\s\\S]*?)</c>'))
  if (!m) return ''
  if (/t="inlineStr"/.test(m[1])) return [...m[2].matchAll(/<t[^>]*>([^<]*)<\/t>/g)].map(x => x[1]).join('')
  const v = (m[2].match(/<v>([^<]*)<\/v>/) || [])[1] || ''
  if (!/t="s"/.test(m[1])) return v
  const shared = [...(zipPart(bytes, 'xl/sharedStrings.xml') || '').matchAll(/<si>([\s\S]*?)<\/si>/g)]
    .map(x => [...x[1].matchAll(/<t[^>]*>([^<]*)<\/t>/g)].map(t => t[1]).join(''))
  return shared[Number(v)] || ''
}
// The number format of a cell in the saved file: 50 in a percent cell reads 5000%.
function cellFormat(bytes, ref) {
  const style = (zipPart(bytes, 'xl/worksheets/sheet1.xml').match(new RegExp('<c r="' + ref + '"[^>]* s="(\\d+)"')) || [])[1]
  const styles = zipPart(bytes, 'xl/styles.xml'), xf = [...styles.match(/<cellXfs[\s\S]*?<\/cellXfs>/)[0].matchAll(/<xf ([^>]*)>/g)][Number(style || 0)][1]
  const id = xf.match(/numFmtId="(\d+)"/)[1], own = styles.match(new RegExp('<numFmt numFmtId="' + id + '" formatCode="([^"]*)"'))
  return own ? own[1] : id
}

try {
  const page = await openEditor(browser, { viewport: { width: 1280, height: 900 } })
  const exec = async (a, p = {}) => { const r = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p); assert.equal(r.success, true, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  // cells with the native headers hidden at this viewport: B3 and D6
  const B3 = [125, 66], D6 = [250, 126]
  let snapId = 0, disk = null
  const dirty = async () => { const b = await exec('debug_save_books'); return b.posts > b.snapPosts }
  // each save is checked the way LibreOfficeEditor.saveDocument does (savedInputCheck.js): a healthy save must read the
  // value typed last back positively; "could not confirm" (null) counts as a failure too
  let verified = 0, pendingSaves = 0
  const save = async () => {
    const r = await page.evaluate(id => window.__loExecutor.executeCommand('export_document', { name: 'Book.xlsx', saveSnapshotId: id })
      .then(r => { if (!r.success) throw Error(JSON.stringify(r)); return { bytes: Array.from(r.bytes), verify: r.verify || null } }), ++snapId)
    disk = r.bytes
    if (r.verify && r.verify.pending) pendingSaves++
    else if (r.verify) {
      verified++
      const has = await exportHasLatestInput(new Uint8Array(disk), r.verify)
      if (has !== true) results.push(['save check did not read the latest input back (' + has + '): ' + JSON.stringify(r.verify) + ' B3=' + JSON.stringify(cellValue(disk, 'B3')), false])
    }
  }
  // Cmd+S on a dirty editor exports straight away; a clean one settles first (LibreOfficeEditor.runFlush)
  // cellOpen: the cell is still being typed into, so the engine must answer CELL_EDIT_NOT_ENDED, not settled
  // (#2657 second block, failure 2: a clean sheet would otherwise look saved without the typed input)
  const saveIfDirty = async (cellOpen = false) => {
    if (await dirty()) { await save(); return }
    const r = await exec('get_doc_kind', { settle: true })
    // OLD_WORKER=1: negative control against a worker without the settle answer (its result has no settled flag)
    if (!process.env.OLD_WORKER) {
      if (cellOpen) {
        assert.equal(r.settled, false, 'the engine answers that a cell is still being typed into')
        assert.equal(r.code, 'CELL_EDIT_NOT_ENDED', 'the engine names the open cell')
      } else assert.equal(r.settled, true, 'the engine answers that it settled')
    }
    if (await dirty()) await save()
  }
  // Cmd+S / retry (final=false) and close / quit (final=true) with the cell still open: the host settles with commitCell
  // (LibreOfficeEditor.settleEngineInput); a commit makes the sheet dirty on the host side, so it is saved
  const saveCommitting = async (final = false) => {
    const r = await exec('get_doc_kind', { settle: true, commitCell: true, ...(final ? { endTextEdit: true } : {}) })
    assert.equal(r.settled, true, 'the open cell was committed: ' + JSON.stringify(r))
    await save()
    return r
  }
  const activeCell = async () => (await exec('sheet_get_active_cell', {})).address
  const lastCellEdit = async () => { const e = (await exec('debug_save_books')).cellEdits; return e.length ? e[e.length - 1] : null }
  const cdp = await page.createCDPSession()
  const ime = async (pinyin, text) => {
    await cdp.send('Input.imeSetComposition', { text: pinyin, selectionStart: pinyin.length, selectionEnd: pinyin.length }); await pause(400)
    await cdp.send('Input.insertText', { text }); await exec('get_ui_state', {}); await pause(300)
  }
  const type = async text => { for (const ch of text) { await page.keyboard.type(ch); await exec('get_ui_state', {}); await pause(60) } }
  const fresh = async () => {
    await exec('load_document', { bytes: Array.from(fs.readFileSync(TEMPLATE)), name: 'Book.xlsx' })
    await exec('set_chrome', { all: false }); await pause(1500)
    snapId = 0; await save()
    await page.mouse.click(...B3); await pause(500)
  }
  // fresh() has just pressed on B3. The engine takes a second press at the same point within 500 ms of its own clock as
  // a double click: B3 opens for editing and a drag from it marks no range (dev-board#3073: B3=9, B4=2, B5=3, B6=4).
  // A press on another cell in between makes the next one a single click, however fast or slow the machine is.
  const leaveB3 = () => page.mouse.click(...D6)
  const results = []
  const checkAt = (label, ref, expected) => { const actual = cellValue(disk, ref); const ok = actual === expected; results.push([label + ' (' + ref + ')', ok, actual, expected]); console.log((ok ? 'ok   ' : 'FAIL ') + label + ': ' + ref + ' on disk=' + JSON.stringify(actual) + ' want ' + JSON.stringify(expected)) }
  const check = (label, expected) => { const actual = cellValue(disk, 'B3'); const ok = actual === expected; results.push([label, ok, actual, expected]); console.log((ok ? 'ok   ' : 'FAIL ') + label + ': B3 on disk=' + JSON.stringify(actual) + ' want ' + JSON.stringify(expected)) }
  const cases = {
    'click-cell': async () => {
      await fresh(); await type('123'); await page.mouse.click(...D6); await pause(800); await saveIfDirty(); check('click another cell, Cmd+S', '123')
      await saveIfDirty(); check('click another cell, second Cmd+S', '123')
    },
    'click-cell-at-once': async () => {
      await fresh(); await type('123'); await page.mouse.click(...D6); await saveIfDirty(); check('click another cell and Cmd+S at once', '123')
    },
    'enter-at-once': async () => {
      await fresh(); await type('123'); await page.keyboard.press('Enter'); await saveIfDirty(); check('Enter and Cmd+S at once', '123')
    },
    // text and Chinese in a cell (shared strings in the file)
    'text-cell': async () => {
      await fresh(); await type('abc'); await ime('ceshi', '测试'); await page.mouse.click(...D6); await saveIfDirty()
      check('text and Chinese typed in a cell, click another cell, Cmd+S', 'abc测试')
      await fresh(); await ime('zhongwen', '中文'); await page.keyboard.press('Enter'); await saveIfDirty()
      check('Chinese typed in a cell, Enter and Cmd+S at once', '中文')
    },
    'autosave-in-cell': async () => {
      await fresh(); await type('12'); await pause(1500); await saveIfDirty(true) // the autosave while the cell is still being typed in
      await type('3'); await page.mouse.click(...D6); await saveIfDirty(); check('autosave while typing in the cell, click another cell, Cmd+S / close', '123')
    },
  }
  // dev-board#2825: the cell is never left
  Object.assign(cases, {
    'cmd-s-in-cell': async () => {
      await fresh(); await type('123'); const r = await saveCommitting(false)
      results.push(['Cmd+S in the cell answers committedCell', r.committedCell === true, r.committedCell, true])
      check('typing in a cell, Cmd+S without leaving it', '123')
      const at = await activeCell(); results.push(['the selection stays on B3 after the commit', at === 'B3', at, 'B3'])
      await type('9'); await saveCommitting(false); check('typing over the same cell again, Cmd+S', '9')
      // r2 fix 3: the cell is not left marked, so the next Enter moves down as usual (a marked cell would keep B3)
      await type('5'); await page.keyboard.press('Enter'); await type('6'); await page.keyboard.press('Enter'); await saveIfDirty()
      checkAt('after the commit, typing and Enter moves down as usual', 'B3', '5'); checkAt('after the commit, the next cell typed after Enter', 'B4', '6')
    },
    // r2 fix 3: a marked range B3:B5 with the active cell inside it (B4): the commit keeps the range and the active cell
    'range-in-cell': async () => {
      await fresh()
      await leaveB3()
      await page.mouse.move(...B3); await page.mouse.down(); await page.mouse.move(B3[0], B3[1] + 20, { steps: 4 })
      await page.mouse.move(B3[0], B3[1] + 40, { steps: 4 }); await page.mouse.up(); await pause(400) // B3:B5 marked, active B3
      const marked = await exec('debug_selected_range')
      results.push(['range: the drag marked B3:B5, no cell opened', marked.range === 'B3:B5' && marked.editing === false, marked.range + (marked.editing === false ? '' : ' editing=' + marked.editing), 'B3:B5'])
      await type('9'); await page.keyboard.press('Enter'); await pause(200) // B3 = 9, active B4 inside the range
      await type('1'); const r = await saveCommitting(false)
      results.push(['Cmd+S in a cell of a marked range answers committedCell', r.committedCell === true, r.committedCell, true])
      checkAt('range: the cell typed into is committed', 'B4', '1'); checkAt('range: the cell before it is untouched', 'B3', '9')
      // the active cell is still B4: typing replaces B4 (not B3, the range start, where select() would have put it)
      await type('2'); await page.keyboard.press('Enter'); await type('3'); await page.keyboard.press('Enter')
      // the range is still marked: Enter on its last cell wraps to its first (B3), not out of it to B6
      await type('4'); await page.keyboard.press('Enter'); await saveIfDirty()
      checkAt('range: typing after the commit goes to the same active cell', 'B4', '2')
      checkAt('range: Enter moves on inside the range', 'B5', '3')
      checkAt('range: Enter on the last cell wraps to the first (range kept)', 'B3', '4')
      checkAt('range: nothing went out of the range', 'B6', '')
    },
    // r2, review item 5: Enter on a broken formula or a value a validity rule refuses could raise a Calc dialog that
    // holds the engine. The worker does not press Enter then: the settle answers CELL_EDIT_NOT_ENDED at once (the host
    // gives the settle 5 s), the cell is left being edited, nothing new is saved and the engine keeps answering.
    'invalid-in-cell': async () => {
      const within = (ms, a, p = {}) => Promise.race([
        page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p),
        pause(ms).then(() => ({ success: false, timedOut: true })),
      ])
      const leftOpen = async label => {
        for (const final of [false, true]) { // Cmd+S / retry, then close / quit
          const t0 = Date.now()
          const r = await within(5000, 'get_doc_kind', { settle: true, commitCell: true, ...(final ? { endTextEdit: true } : {}) })
          const what = label + (final ? ', close / quit' : ', Cmd+S')
          results.push([what + ': the settle answers within the host\'s 5 s', !r.timedOut, r.timedOut ? 'timed out' : (Date.now() - t0) + ' ms', 'answer'])
          results.push([what + ': not committed, CELL_EDIT_NOT_ENDED', r.settled === false && r.code === 'CELL_EDIT_NOT_ENDED' && r.committedCell === false,
            JSON.stringify({ settled: r.settled, code: r.code, committedCell: r.committedCell }), 'not settled, CELL_EDIT_NOT_ENDED'])
        }
        const alive = await within(5000, 'sheet_get_active_cell', {})
        results.push([label + ': the engine still answers (no dialog holding it)', alive.success === true && alive.address === 'B3', JSON.stringify(alive), 'B3'])
        const still = await lastCellEdit(); results.push([label + ': the cell is left being edited (the bar keeps the hint)', still === true, still, true])
        if (await dirty()) await save()
        check(label + ': nothing new saved', '')
      }
      await fresh(); await type('=A1+'); await pause(300); await leftOpen('broken formula =A1+')
      await fresh()
      await exec('sheet_set_data_validation', { range: 'B3', type: 'wholeNumber', operator: 'between', value1: '1', value2: '10', errorMessage: '1-10' })
      await leaveB3(); await page.mouse.click(...B3); await pause(300)
      await type('99'); await pause(300); await leftOpen('value refused by a validity rule (1-10, typed 99)')
    },
    'close-quit-in-cell': async () => {
      await fresh(); await ime('ceshi', '测试'); await saveCommitting(true); check('Chinese typed in a cell, close the tab / quit without leaving it', '测试')
    },
    'autosave-in-cell-reported': async () => {
      await fresh(); await type('45'); await pause(1500)
      const open = await lastCellEdit(); results.push(['the worker reports the open cell (the bar shows the hint, not saved)', open === true, open, true])
      await saveIfDirty(true) // autosave: no commit, the open cell is left alone
      check('autosave while the cell is open writes nothing new', '')
      await saveCommitting(false); check('then Cmd+S commits it', '45')
      const closed = await lastCellEdit(); results.push(['the worker reports the cell closed after the commit', closed === false, closed, false])
    },
    // pinyin still being composed: the host does not ask for a commit (LibreOfficeEditor.settleEngineInput gives up while
    // _imeComposing), so the settle is not settled and the file has neither the pinyin nor the earlier digit
    'composition-in-cell': async () => {
      await fresh(); await type('1')
      await cdp.send('Input.imeSetComposition', { text: 'zhong', selectionStart: 5, selectionEnd: 5 }); await pause(400)
      await saveIfDirty(true)
      const v = cellValue(disk, 'B3'); results.push(['no half-typed pinyin on disk', !/zhong/.test(v), v, 'no "zhong"'])
      await cdp.send('Input.insertText', { text: '中' }); await exec('get_ui_state', {}); await pause(300)
      await saveCommitting(false); check('composition finished, then Cmd+S without leaving the cell', '1中')
    },
  })
  // The retry link commits the open cell too, and then gives the keyboard back to the document (keepTyping): typing on
  // continues the text of that cell. Each pair is compared with the same text typed in one go, so a number, a date or
  // an auto-completed entry ends the way it does without the retry.
  const retry = async () => {
    const r = await exec('get_doc_kind', { settle: true, commitCell: true, keepTyping: true })
    if (r.committedCell || await dirty()) await save()
    return r
  }
  const same = (label, actual, expected) => { const ok = actual === expected; results.push([label, ok, actual, expected]); console.log((ok ? 'ok   ' : 'FAIL ') + label + ': ' + JSON.stringify(actual) + ' want ' + JSON.stringify(expected)) }
  const leave = async () => { await page.keyboard.press('Enter'); await saveIfDirty() }
  const back = async () => { await page.keyboard.press('Backspace'); await exec('get_ui_state', {}); await pause(60) }
  const editing = async () => (await exec('debug_selected_range')).editing
  const fill = (cell, text) => exec('sheet_write_cells', { startCell: cell, rows: [[text]] })
  Object.assign(cases, {
    'retry-then-type': async () => {
      for (const [first, rest, above] of [['zqbfkqz', 'zqbfmqz'], ['1.0', '5'], ['3-1', '2'], ['007', '1'], ['5%', '0'], ['5', '0%'], ['5%', ' off'], ['-5%', '0'], ['12:30', ':15'], ['$5', '0'], ['1 1/2', ' cup'], ['1e3', '0'], ['Ap', 'ril', 'Apple'], ['a b ', 'c'], ["'01", '2']]) {
        const before = async () => { await fresh(); if (above) { await fill('B2', above); await leaveB3(); await pause(600); await page.mouse.click(...B3); await pause(300) } }
        await before(); await type(first + rest); await leave(); const want = cellValue(disk, 'B3')
        assert.ok(want, first + rest + ' typed in one go: in the file')
        await before(); await type(first); const r = await retry()
        same('retry ' + first + ': committed', r.committedCell, true)
        const kept = cellValue(disk, 'B3')
        same('retry ' + first + ': the cell is closed', await editing(), false)
        await retry(); await type(rest); await leave()
        same('retry ' + first + ', then ' + rest + ' (the file had ' + kept + ')', cellValue(disk, 'B3'), want)
      }
    },
    'retry-then-type-more': async () => {
      await fresh(); await ime('ceshi', '测试'); await retry(); await ime('wenzi', '文字'); await retry(); await type('ab'); await leave()
      check('Chinese, retry, Chinese, retry, letters', '测试文字ab')
      await fresh(); await type('abc'); await retry(); await back(); await type('d'); await leave()
      check('retry, Backspace, typing on', 'abd')
      const long = 'abcdefghi '.repeat(30)
      await fresh(); await exec('insert_at_cursor', { text: long }); await retry()
      const t0 = Date.now(); await type('z'); console.log('     typing on after ' + long.length + ' characters: ' + (Date.now() - t0) + ' ms')
      await leave(); check('retry after a long text, typing on', long + 'z')
    },
    // the first thing after the retry is a paste (the same command Cmd+V sends)
    'retry-then-paste': async () => {
      const paste = text => page.evaluate(text => window.__loExecutor.executeCommand('replace_selection', { text, clipboard: true }), text)
      for (const [first, text, want] of [['abc', 'def', 'abcdef'], ['1.0', '5', '1.05'], ['5%', '0', null], ['测试', '文字\n', '测试文字']]) {
        await fresh(); await type(first + text.trim()); await leave(); const typed = cellValue(disk, 'B3'); if (want) check(first + text.trim() + ' typed in one go', want)
        await fresh(); await type(first); await retry(); await paste(text); await leave(); check('retry ' + first + ', then pasting ' + JSON.stringify(text), typed)
      }
      await fresh(); await type('abc'); await retry(); await paste('def'); await type('g'); await leave(); check('retry, pasting, typing on', 'abcdefg')
      for (const text of ['x\ty', 'x\ny']) {
        await fresh(); await type('abc'); await retry(); const r = await paste(text)
        same('retry, pasting ' + JSON.stringify(text) + ': refused with the notice', [r.success, r.code].join(' '), 'false INPUT_NOT_TAKEN')
        await save(); check('and the text typed before stays', 'abc')
        await paste(text); await save(); check('pasted once more: replaces, as always', 'x')
      }
      await fresh(); await type('abc'); await retry(); await page.mouse.click(...D6); await pause(600); await paste('x'); await save()
      check('retry, a click on another cell, pasting', 'abc'); checkAt('retry, a click on another cell, pasting', 'D6', 'x')
      // not the retry link, only noted: a paste while the cell is still open for typing
      await fresh(); await type('abc'); await paste('def'); await leave(); console.log('     no retry, pasting into an open cell: B3 on disk=' + JSON.stringify(cellValue(disk, 'B3')))
    },
    // a % of the user's own stays: in a cell that was a percent cell before, and one typed again after the retry
    'retry-percent': async () => {
      const percentCell = async () => { await fresh(); await type('3%'); await leave(); await leaveB3(); await pause(600); await page.mouse.click(...B3); await pause(300) }
      for (const [first, rest] of [['5', '0'], ['5', '0%'], ['50', '%'], ['5%', '0']]) {
        await percentCell(); await type(first + rest); await leave(); const want = cellValue(disk, 'B3')
        // the engine adds its own % to a number typed into a percent cell: 50% typed there ends as the text 50%%, retry or not
        if (first + rest === '50') check('percent cell: 50 typed in one go', '0.5'); else console.log('     percent cell: ' + first + rest + ' typed in one go, no retry: ' + JSON.stringify(want))
        await percentCell(); await type(first); await retry(); await type(rest); await leave(); check('percent cell: retry ' + first + ', then ' + rest, want)
      }
      await fresh(); await type('5%'); await retry(); await back(); await type('0%'); await leave(); check('retry 5%, Backspace, 0%', '0.5')
      await fresh(); await type('5%07'); await leave(); const want = cellValue(disk, 'B3')
      await fresh(); await type('5%'); await retry(); await type('0'); await retry(); await type('7'); await leave(); check('retry 5%, then 0, retry, then 7', want)
      await fresh(); await type('12.5%%'); await leave(); const two = cellValue(disk, 'B3')
      await fresh(); await type('12.5%'); await retry(); await type('%'); await leave(); check('retry 12.5%, then %', two)
      await fresh(); await type('50%'); await retry(); const kept = cellValue(disk, 'B3') + ' as ' + cellFormat(disk, 'B3')
      await back(); await page.keyboard.press('Escape'); await pause(300); await save()
      same('50%, retry, Backspace, Esc: what the retry saved', cellValue(disk, 'B3') + ' as ' + cellFormat(disk, 'B3'), kept)
      for (const [text, n, rest] of [['50%', 1, ''], ['50%', 1, '5'], ['50%', 1, '%'], ['50%', 2, ''], ['5%', 1, '0'], ['3-1', 1, ''], ['3-1', 2, ''], ['3-1', 0, '5'], ['12:30', 1, ''], ['12:30', 3, ''], ['12:30', 0, '5']]) {
        const run = async again => { await fresh(); await type(text); if (again) await retry(); for (let i = 0; i < n; i++) await back(); await type(rest); await leave(); return cellValue(disk, 'B3') + ' as ' + cellFormat(disk, 'B3') }
        same(text + ', retry, ' + n + ' Backspace' + (rest && ', ' + rest) + ': as without the retry', await run(true), await run(false))
      }
    },
    // nothing typed after the retry: the cell stays as Enter would leave it, closed, nothing new to save, also after Esc
    'retry-then-nothing': async () => {
      for (const text of ['abc', '1.0', '2027-03-01']) {
        await fresh(); await type(text); await leave(); const want = cellValue(disk, 'B3')
        await fresh(); await type(text); await retry(); check('retry ' + text + ', nothing typed after it', want)
        await pause(1500)
        same('retry ' + text + ': closed and nothing new to save', JSON.stringify([await editing(), await dirty(), await lastCellEdit()]), '[false,false,false]')
        await page.keyboard.press('Escape'); await pause(300); await save(); check('retry ' + text + ', Esc', want)
        await type('x'); await leave(); check('retry ' + text + ', Esc, then typing starts a new entry', 'x')
      }
    },
    // the user went elsewhere, changed the cell another way, or was not typing in a cell: nothing of the retry is left
    'retry-not-continued': async () => {
      await fresh(); await type('abc'); await retry(); await page.mouse.click(...D6); await pause(600); await page.mouse.click(...B3); await pause(600)
      await type('x'); await leave(); check('retry, a click on another cell and back, typing', 'x')
      await fresh(); await type('100'); await retry(); await pause(600); await page.mouse.click(...B3); await pause(600)
      await type('200'); await leave(); check('retry, a click on the same cell, typing', '200')
      await fresh(); await type('abc'); await retry(); await page.mouse.click(...D6); await type('x'); await leave()
      check('retry, a click on another cell, typing', 'abc'); checkAt('retry, a click on another cell, typing', 'D6', 'x')
      await fresh(); await type('abc'); await retry(); await fill('B3', 'other'); await type('x'); await leave()
      check('retry, the cell changed by something else, typing', 'x')
      await fresh(); await fill('B3', 'old'); await retry(); same('retry with no cell being typed into opens none', await editing(), false)
      await type('x'); await leave(); check('retry with no cell being typed into, typing', 'x')
      await fresh(); await type('=1+1'); const r = await retry(); same('retry on a formula does not commit it', r.code, 'CELL_EDIT_NOT_ENDED')
      await type('+1'); await leave(); check('retry on a formula, typing on', '3')
    },
    // what a cell already holds: neither the retry nor Esc after it changes it, with the cell closed or opened with a double click
    'retry-on-kept-cells': async () => {
      for (const text of ['=1+2', '2027-03-01', 'line 1\nline 2', '1.50']) {
        const name = 'retry on a cell holding ' + JSON.stringify(text)
        await fresh(); await fill('B3', text); await save(); const want = cellValue(disk, 'B3'); assert.ok(want, name + ': in the file')
        await retry(); same(name + ' opens none', await editing(), false); await save(); check(name, want)
        await leaveB3(); await pause(600); await page.mouse.click(...B3, { count: 2 }); await pause(500); same(name + ', double click: opens', await editing(), true)
        const r = await retry(); same(name + ', opened with a double click: left open', r.code, 'CELL_EDIT_NOT_ENDED')
        await page.keyboard.press('Escape'); await pause(300); await save(); check(name + ', opened with a double click, then Esc', want)
      }
    },
    'retry-in-range': async () => {
      await fresh(); await leaveB3()
      await page.mouse.move(...B3); await page.mouse.down(); await page.mouse.move(B3[0], B3[1] + 20, { steps: 4 })
      await page.mouse.move(B3[0], B3[1] + 40, { steps: 4 }); await page.mouse.up(); await pause(400)
      await type('9'); await page.keyboard.press('Enter'); await pause(200)
      await type('1'); await retry(); await type('2'); await page.keyboard.press('Enter'); await type('3'); await leave()
      checkAt('retry in a marked range, typing on', 'B4', '12'); checkAt('then Enter moves on inside it', 'B5', '3'); checkAt('the cell before', 'B3', '9')
    },
  })
  const selected = Object.entries(cases).filter(([name]) => !ONLY.length || ONLY.includes(name))
  assert.ok(selected.length, 'no such case: ' + ONLY)
  for (let round = 1; round <= ROUNDS; round++)
    for (const [name, run] of selected) if (round === 1 || !name.startsWith('retry-')) { console.log('-- ' + name + ' round ' + round); await run() }
  const failed = results.filter(r => !r[1])
  assert.equal(failed.length, 0, failed.length + ' of ' + results.length + ' checks failed:\n' + failed.map(f => f[0] + ': ' + JSON.stringify(f[2]) + ' want ' + JSON.stringify(f[3])).join('\n'))
  console.log('PASS Excel cell typing reaches the saved file after leaving the cell (' + results.length + ' checks, ' + verified + ' saves read back by savedInputCheck, ' + pendingSaves + ' pending)')
} finally { await browser.close(); await new Promise(r => server.close(r)) }
