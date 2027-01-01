#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real engine: the engine thread's stack stays where it was over a long session in Word, Excel and PowerPoint files.
//
// The engine thread has 128 KB of stack. A UNO exception that reached JS left the stack pointer where the throwing frame
// had it, so every caught exception kept 368 bytes or more for good. Reading the toolbar state with the cursor in a table
// throws twice; undo with nothing to undo throws once. After some minutes of selecting text in a table the engine died.
//
// Each format gets at least 500 steps in one engine: typing, selecting, moving between cells, saving, switching files,
// with the reads the host sends after each step. Then the shapes a restore could get wrong: a throw after an await, two
// commands interleaved, a throw inside a listener called from the engine, a command run from a command.
//
// Run:  npm run test:lowa-engine-stack   (from frontend/)
// Env:  as run.mjs. LOWA_STACK_STEPS: steps per format (default 500). LOWA_STACK_WITHOUT=calls|messages|both takes the
//       fix out of the served files, to see this test fail. LOWA_STACK_KINDS=word,excel,powerpoint picks the formats.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const STEPS = Number(process.env.LOWA_STACK_STEPS || 500)
const WITHOUT = process.env.LOWA_STACK_WITHOUT || ''
const KINDS = (process.env.LOWA_STACK_KINDS || 'word,excel,powerpoint').split(',')

const zipBytes = async files => {
  const zip = new JSZip()
  for (const [name, xml] of Object.entries(files)) zip.file(name, '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>' + xml)
  return Array.from(await zip.generateAsync({ type: 'uint8array' }))
}
const PKG = 'http://schemas.openxmlformats.org/package/2006/'
const REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
const types = parts => '<Types xmlns="' + PKG + 'content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>'
  + parts.map(([p, t]) => `<Override PartName="${p}" ContentType="application/vnd.openxmlformats-officedocument.${t}+xml"/>`).join('') + '</Types>'
const rels = target => `<Relationships xmlns="${PKG}relationships"><Relationship Id="rId1" Type="${REL}/${target[0]}" Target="${target[1]}"/></Relationships>`
const ROWS = 6, COLS = 3
function docx(title) {
  const p = t => `<w:p><w:r><w:t>${t}</w:t></w:r></w:p>`
  const row = r => '<w:tr>' + Array.from({ length: COLS }, (_, c) => `<w:tc><w:tcPr><w:tcW w:w="3000" w:type="dxa"/></w:tcPr>${p(`cell${r}x${c}`)}</w:tc>`).join('') + '</w:tr>'
  return zipBytes({
    '[Content_Types].xml': types([['/word/document.xml', 'wordprocessingml.document.main']]),
    '_rels/.rels': rels(['officeDocument', 'word/document.xml']),
    'word/document.xml': `<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${p(title)}<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid>${'<w:gridCol w:w="3000"/>'.repeat(COLS)}</w:tblGrid>${Array.from({ length: ROWS }, (_, r) => row(r)).join('')}</w:tbl>${p('closing paragraph')}<w:sectPr/></w:body></w:document>`,
  })
}
const xlsx = title => zipBytes({
  '[Content_Types].xml': types([['/xl/workbook.xml', 'spreadsheetml.sheet.main'], ['/xl/worksheets/sheet1.xml', 'spreadsheetml.worksheet']]),
  '_rels/.rels': rels(['officeDocument', 'xl/workbook.xml']),
  'xl/workbook.xml': `<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="${REL}"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>`,
  'xl/_rels/workbook.xml.rels': rels(['worksheet', 'worksheets/sheet1.xml']),
  'xl/worksheets/sheet1.xml': `<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>${title}</t></is></c></row></sheetData></worksheet>`,
})
const pptx = () => Array.from(fs.readFileSync(path.join(here, 'fixtures/impress-smoke.pptx')))

// Worker actions for this test only, added to the served copy. Reading a document property that is not there throws in
// the engine in all three formats.
const DEBUG = `
  debug_stack() { return { success: true, sp: stackSave(), kept: self.__kept || 0 }; },
  async debug_stack_shapes() {
    const boom = () => { try { xModel.getDocumentProperties().getUserDefinedProperties().getPropertyValue('no such property'); return 0; } catch (e) { return 1; } };
    const out = { success: true, thrown: 0 }, start = stackSave();
    for (let i = 0; i < 20; i++) out.thrown += boom();
    out.calls = start - stackSave();
    let heard = 0, inside = null;
    const listener = zetajs.unoObject([css.util.XModifyListener], {
      disposing() {},
      modified() { const s = stackSave(); heard += boom(); inside = s - stackSave(); },
    });
    const was = xModel.isModified();
    let s = stackSave();
    xModel.addModifyListener(listener); xModel.setModified(!was); xModel.setModified(was); xModel.removeModifyListener(listener);
    out.heard = heard; out.inside = inside; out.listener = s - stackSave();
    s = stackSave(); out.nested = EXEC.debug_stack_throw({}).thrown; out.nestedKept = s - stackSave();
    for (let i = 0; i < 5; i++) {
      await new Promise(r => setTimeout(r, 5));
      s = stackSave(); out.thrown += boom(); out.awaited = Math.max(out.awaited || 0, s - stackSave());
    }
    return out;
  },
  debug_stack_throw() { let thrown = 0; try { xModel.getDocumentProperties().getUserDefinedProperties().getPropertyValue('no such property'); } catch (e) { thrown = 1; } return { success: true, thrown }; },
  debug_stack_leave() { stackRestore(stackSave() - 368); return { success: true }; },
`
const swap = (s, from, to) => { assert.equal(s.split(from).length, 2, 'served file no longer has: ' + from); return s.replace(from, () => to) }
function patchServed(url, content) {
  if (url === '/zeta.js') {
    const fixed = 'stackRestore(sp);'
    return Buffer.from(swap(content.toString(), fixed, /calls|both/.test(WITHOUT) ? '' : 'if (stackSave() < sp) self.__kept = (self.__kept || 0) + 1; ' + fixed))
  }
  if (url === '/office_thread.js') {
    let s = swap(content.toString(), 'const EXEC = {', 'const EXEC = {\n' + DEBUG)
    if (/messages|both/.test(WITHOUT)) s = swap(s, 'if (stackSave() < sp) stackRestore(sp);', '')
    return Buffer.from(s)
  }
  if (/^\/assets\/editor-.*\.js$/.test(url)) {
    return Buffer.from(content.toString().replace(/(['"])get_hyperlink_at_cursor\1/, "$&,'debug_stack','debug_stack_shapes','debug_stack_throw','debug_stack_leave'"))
  }
  return content
}

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
const failures = []
const check = (cond, text) => { console.log((cond ? 'ok   ' : 'FAIL ') + text); if (!cond) failures.push(text) }
try {
  const page = await openEditor(browser, { viewport: { width: 1100, height: 850 } })
  await page.addStyleTag({ content: '#verify,#vlog{display:none!important}' })
  const exec = (a, p = {}) => page.evaluate(async (a, p) => {
    const r = await window.__loExecutor.executeCommand(a, p)
    return r && { ...r, bytes: undefined }
  }, a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const sleep = ms => new Promise(r => setTimeout(r, ms))
  const click = async (x, y, clickCount = 1) => {
    const b = await page.$eval('#qtcanvas', e => { const r = e.getBoundingClientRect(); return [r.left, r.top, r.width, r.height] })
    await page.mouse.click(b[0] + b[2] * x, b[1] + b[3] * y, { clickCount })
    await sleep(400)
  }
  // What the host asks for after a change of the cursor or the selection.
  const hostReads = async () => {
    await ok('get_ui_state'); await ok('get_ui_state', { scope: 'selection' }); await ok('get_selection'); await exec('get_cursor_rect')
  }
  let saves = 0

  const FORMATS = {
    word: {
      name: 'a.docx', open: n => docx('Contract ' + n), async start() { await click(0.5, 0.2) },
      async step(i) {
        const c = i % (ROWS * COLS)
        if (i % 5 === 0) { await ok('find_navigate', { keyword: `cell${Math.floor(c / COLS)}x${c % COLS}`, fromStart: true }); await ok('collapse_selection', { to: 'end' }) }
        else if (i % 5 === 1) await page.keyboard.type('q')
        else if (i % 5 === 2) { await page.keyboard.down('Shift'); await page.keyboard.press('ArrowLeft'); await page.keyboard.up('Shift') }
        else if (i % 5 === 3) { await exec(i % 2 ? 'redo' : 'undo'); await exec('get_cursor_context', { radius: 200 }) }
        else await page.keyboard.press('Tab')
      },
      typed: async () => /cell\dx\dq|qcell/.test(JSON.stringify(await ok('get_document_text', { maxParagraphs: 500 }))),
    },
    excel: {
      name: 'a.xlsx', open: n => xlsx('Book ' + n), async start() { await click(0.5, 0.5) },
      async step(i) {
        if (i % 5 === 0) await ok('sheet_select_range', { range: 'ABCDEF'[i % 6] + (2 + i % 9) })
        else if (i % 5 === 1) { await page.keyboard.type('7'); await page.keyboard.press('Enter') }
        else if (i % 5 === 2) { await page.keyboard.down('Shift'); await page.keyboard.press('ArrowDown'); await page.keyboard.up('Shift') }
        else if (i % 5 === 3) { await exec('redo'); await ok('sheet_get_active_cell') }
        else await page.keyboard.press('Tab')
      },
      typed: async () => JSON.stringify((await ok('sheet_read_range', { range: 'A1:H12' })).rows).includes('7'),
    },
    powerpoint: {
      name: 'a.pptx', open: () => pptx(), async start() {
        await ok('set_chrome', { all: false }); await sleep(1000)
        const box = (await ok('slide_get_page', { slideNumber: 1 })).shapes.find(s => (s.text || '').includes('普通文本框内容'))
        this.edit = async () => { await ok('slide_goto', { slideNumber: 1, shapeName: box.name }); await page.focus('[data-lo-ime]') }
        await this.edit()
      },
      async step(i) {
        if (i % 25 === 0) { await page.keyboard.press('Escape'); await ok('slide_goto', { slideNumber: 2 }); await this.edit() }
        else if (i % 5 === 1) await page.keyboard.type('q')
        else if (i % 5 === 2) { await page.keyboard.down('Shift'); await page.keyboard.press('ArrowLeft'); await page.keyboard.up('Shift') }
        else if (i % 5 === 3) { await exec('redo'); await ok('slide_get_current') }
        else await page.keyboard.press('ArrowRight')
      },
      typed: async () => (await ok('slide_get_page', { slideNumber: 1 })).shapes.some(s => /q/.test(s.text || '')),
    },
  }

  for (const kind of KINDS) {
    const f = FORMATS[kind]
    const t0 = Date.now(), FILE_EVERY = 125, SAVE_EVERY = 25
    let first = null, low = Infinity, typed = false, files = 0
    const kept0 = (await ok('debug_stack')).kept
    for (let i = 0; i < STEPS; i++) {
      if (i % FILE_EVERY === 0) {
        if (i) typed = (await f.typed()) || typed
        await ok('load_document', { name: f.name, bytes: await f.open(++files) })
        await f.start()
        first ??= (await ok('debug_stack')).sp
      }
      await f.step(i)
      await hostReads()
      if (i % SAVE_EVERY === SAVE_EVERY - 1) assert.ok((await ok('export_document', { name: f.name, saveSnapshotId: ++saves })).size > 1000)
      low = Math.min(low, (await ok('debug_stack')).sp)
    }
    typed = (await f.typed()) || typed
    const end = await ok('debug_stack')
    console.log(JSON.stringify({ kind, steps: STEPS, files, first, low, end: end.sp, throws: end.kept - kept0, seconds: Math.round((Date.now() - t0) / 1000) }))
    check(typed, `${kind}: the typed keys reached the document`)
    check(low >= first && end.sp >= first, `${kind}: stack position after ${STEPS} steps, lowest ${first - low} bytes below the start`)
    if (!WITHOUT) check(end.kept > kept0, `${kind}: the session did meet engine exceptions (${end.kept - kept0})`)

    const before = (await ok('debug_stack')).sp
    const s = await ok('debug_stack_shapes')
    check(s.thrown === 25 && s.heard > 0 && s.nested === 1, `${kind}: the engine threw in every shape ${JSON.stringify(s)}`)
    check(s.calls === 0, `${kind}: 20 exceptions in one command keep ${s.calls} bytes`)
    check(s.inside === 0 && s.listener === 0, `${kind}: an exception inside a listener keeps ${s.inside}/${s.listener} bytes`)
    check(s.nestedKept === 0, `${kind}: a command run from a command keeps ${s.nestedKept} bytes`)
    check(s.awaited === 0, `${kind}: an exception after an await keeps ${s.awaited} bytes`)
    // Interleaved: the slow command waits five times while the others throw and return between its parts.
    const both = await page.evaluate(() => {
      const x = (a, p = {}) => window.__loExecutor.executeCommand(a, p)
      return Promise.all([x('debug_stack_shapes'), x('debug_stack_throw'), x('get_ui_state'), x('debug_stack_shapes'), x('undo').catch(() => null), x('debug_stack_throw')])
    })
    check(both[0].thrown === 25 && both[3].thrown === 25 && both[0].awaited === 0 && both[3].awaited === 0, `${kind}: interleaved commands all finish`)
    await ok('debug_stack_leave')
    const after = (await ok('debug_stack')).sp
    check(after === before, `${kind}: the next message starts where the first did (${before - after} bytes)`)
    await ok('get_ui_state')
  }
} finally {
  await Promise.race([browser.close(), new Promise(r => setTimeout(r, 5000))])
  server.close()
}
if (failures.length) { console.error('\n' + failures.length + ' check(s) failed'); process.exit(1) }
console.log('\nengine stack kept: all checks passed')
process.exit(0)
