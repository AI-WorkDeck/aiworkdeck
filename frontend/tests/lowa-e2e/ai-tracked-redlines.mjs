#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI edits in documents that already hold another reviewer's tracked changes (dev-board#2234 / #2237, AI side).
// Real engine, no model: every edit is the exact worker command the orchestrator sends (`__agent: true`).
// Per row: load a fresh copy, tracking on, set the view, optionally a prior user key edit (mixed undo stack),
// run one AI op, export. Judged on the saved .docx (_redline-model.py), not on the screen:
//   - every pre-existing w:ins / w:del / paragraph-mark change survives with its author and date (none accepted,
//     dropped or re-attributed), and no text appears or vanishes outside the AI's own insertion;
//   - every new change is tracked under the AI author;
//   - Undo of the AI op restores the whole document to the pre-op state (char, mark and attribution level),
//     Redo gives the post-op state again.
// Env: AI_REDLINE_VIEWS=all,final,margin,balloons  AI_REDLINE_OPS=<ids>  AI_REDLINE_PRE=clean,mixed
//      AI_REDLINE_WORKER=<path to office_thread.js under test> (default: this tree)  AI_REDLINE_OUT=<dir for failing docx>
// Exit 1 when a row fails that is not in EXPECTED_FAIL, or a listed row passes (XPASS); one JSON line per row on stdout.
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
const judgePy = path.join(here, '_redline-model.py')
const worker = process.env.AI_REDLINE_WORKER || path.resolve(here, '../../src/zetaoffice/public/office_thread.js')
const work = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-ai-redlines-'))
const outDir = process.env.AI_REDLINE_OUT || path.join(work, 'fail')
const AI = 'AI WorkDeck', MCP = 'Claude Code · MCP'

// ---- fixtures ----
// J: the db#2209/#2234 shape. 40 fillers, P1, P2, P3 whose paragraph mark another reviewer deleted, P4, P5.
const FILL = 40
const P3 = '第三段：争议提交仲裁', P4 = '第四段：本合同自签署之日起生效。'
async function joinedDocx() {
  const esc = (t) => t.replace(/&/g, '&amp;').replace(/</g, '&lt;')
  const paras = Array.from({ length: FILL }, (_, i) => `F${i}：填充段落。`).concat(['第一段：甲方应按期付款。', '第二段：乙方应按期交货。', P3, P4, '第五段：未尽事宜另行协商。'])
  const mark = '<w:pPr><w:rPr><w:del w:id="901" w:author="QA Reviewer" w:date="2026-12-10T10:00:00Z"/></w:rPr></w:pPr>'
  const body = paras.map(t => `<w:p>${t === P3 ? mark : ''}<w:r><w:t xml:space="preserve">${esc(t)}</w:t></w:r></w:p>`).join('')
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
  zip.file('_rels/.rels', '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${body}</w:body></w:document>`)
  return Buffer.from(await zip.generateAsync({ type: 'uint8array' }))
}
// T: 1500 paragraphs, 500 ins + 500 del by two other lawyers, 20 comments. P0 ends in 我方律师's ins + del.
const tracked = fs.readFileSync(path.join(here, 'fixtures/tracked-1000.docx'))

// ---- AI ops (what the model's tools send) ----
// sel: a user selection the AI acts on ("改一下我选中的这段"); worker debug_select2 places it like a mouse drag.
const J3 = FILL + 2, J4 = FILL + 3
const OPS = [
  { id: 'J-sel-del', doc: 'J', sel: { a: J3, ao: P3.length - 2, b: J4, bo: 2 }, op: ['delete_selection', {}], want: '' },
  { id: 'J-sel-repl', doc: 'J', sel: { a: J3, ao: P3.length - 2, b: J4, bo: 2 }, op: ['replace_selection', { text: '仲裁。第四条' }], want: '仲裁。第四条' },
  { id: 'J-para-del', doc: 'J', para: [J3, J4], op: ['delete_selection', {}], want: '' },
  { id: 'J-anchor-repl', doc: 'J', find: '争议提交仲裁', op: ['replace_at_position', { newText: '争议提交北京仲裁委员会仲裁' }], want: '北京仲裁委员会' },
  { id: 'J-mcp-apply', doc: 'J', find: '争议提交仲裁', author: MCP, op: ['replace_at_position', { newText: '争议提交上海仲裁委员会仲裁' }], want: '上海仲裁委员会' },
  { id: 'T-mid-del', doc: 'T', sel: { a: 0, ao: 3, b: 1, bo: 3 }, op: ['delete_selection', {}], want: '' },
  { id: 'T-mid-repl', doc: 'T', sel: { a: 0, ao: 3, b: 1, bo: 3 }, op: ['replace_selection', { text: '【AI改写】' }], want: '【AI改写】' },
  { id: 'T-three-del', doc: 'T', sel: { a: 0, ao: 3, b: 2, bo: 3 }, op: ['delete_selection', {}], want: '' },
  { id: 'T-para-del', doc: 'T', para: [0, 1], op: ['delete_selection', {}], want: '' },
  { id: 'T-anchor-in-ins', doc: 'T', find: '补充约定第1项', op: ['replace_at_position', { newText: '补充约定第一项' }], want: '一' },
  { id: 'T-mcp-apply', doc: 'T', find: '补充约定第4项', author: MCP, op: ['replace_at_position', { newText: '补充约定第四项' }], want: '四' },
]
// A prior user key edit routed through the worker's own key path (the detoured one in Final/Margin for J).
// Kept outside every op's selection and find text (filler F10), or Final view hides what the op looks for.
const PRIOR = { J: { sel: { a: 10, ao: 3, b: 10, bo: 3 }, key: 'delete_backward' }, T: { sel: { a: 2, ao: 6, b: 2, bo: 6 }, key: 'delete_backward' } }

const DEBUG = String.raw`
  debug_select2(p) {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0; const at = {};
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.a) at.a = el; if (k === p.b) at.b = el; k++; if (k > p.b) break } }
    const a = text.createTextCursorByRange(at.a.getStart()); a.goRight(p.ao, false);
    const b = text.createTextCursorByRange(at.b.getStart()); b.goRight(p.bo, false);
    const vc = ctrl.getViewCursor(); vc.gotoRange(a, false); vc.gotoRange(b, true);
    return { success: true, text: String(vc.getString()) };
  },
`
function patchServed(u, c) {
  if (u === '/office_thread.js') return Buffer.from(c.toString('utf8').replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  if (/^\/assets\/editor-.*\.js$/.test(u)) {
    return Buffer.from(c.toString('utf8').replace("'get_hyperlink_at_cursor'", "'get_hyperlink_at_cursor','debug_select2'").replace('"get_hyperlink_at_cursor"', '"get_hyperlink_at_cursor","debug_select2"'), 'utf8')
  }
  return c
}
const py = (...args) => JSON.parse(execFileSync('python3', ['-I', judgePy, ...args], { maxBuffer: 64 << 20 }).toString())

preflight()
const views = (process.env.AI_REDLINE_VIEWS || 'all,final,margin,balloons').split(',')
const only = process.env.AI_REDLINE_OPS ? new Set(process.env.AI_REDLINE_OPS.split(',')) : null
const pres = (process.env.AI_REDLINE_PRE || 'clean,mixed').split(',')
const docs = { J: await joinedDocx(), T: tracked }
const server = await startServer({ patchServed, extraFiles: { '/office_thread.js': worker } })
const browser = await launchBrowser(await loadPuppeteer())
// Known failures on master 45f07f119 (2026-12-11), keyed by card. Strict: a listed row that fails is reported as
// expected (expectFail), a listed row that PASSES is XPASS and fails the run, so the fix PR must delete its line here.
const EXPECTED_FAIL = [
  // margin/balloons: the AI edit drops another reviewer's hidden w:del and turns part of their w:ins into a bare AI w:del
  ['dev-board#2244', /^T-(mid-del|mid-repl|para-del|three-del)\.(margin|balloons)\./],
  // undo/redo of a multi-paragraph edit over existing redlines: redo hangs in margin/balloons, undo hangs or corrupts
  ['dev-board#2237', /^J-(sel-del|sel-repl|para-del)\.(margin|balloons)\./],
  ['dev-board#2237', /^T-(mid-repl|para-del|three-del)\.(all|final)\./],
]
const expectedFail = (tag) => (EXPECTED_FAIL.find(([, re]) => re.test(tag)) || [])[0]
let failed = 0, rows = 0, expected = 0, xpass = 0
try {
  let page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(a + ': ' + JSON.stringify(r).slice(0, 200)); return r }
  const save = async (name) => { const f = path.join(work, name + '.docx'); const r = await ok('export_document', { name: 'x.docx' }); fs.writeFileSync(f, Buffer.from(Object.values(r.bytes))); return f }
  // T-three-del hangs the engine on undo (dev-board#2237, master and #2271): run it last.
  for (const o of [...OPS.filter(x => x.id !== 'T-three-del'), ...OPS.filter(x => x.id === 'T-three-del')]) {
    if (only && !only.has(o.id)) continue
    for (const view of views) for (const pre of pres) {
      rows++
      const tag = `${o.id}.${view}.${pre}`, row = { row: tag }
      try {
        await ok('load_document', { name: o.doc + '.docx', bytes: Array.from(docs[o.doc]) })
        await ok('set_track_changes', { on: true })
        await ok('set_revision_view', { mode: view })
        if (pre === 'mixed') {
          await ok('debug_select2', PRIOR[o.doc].sel)
          await ok(PRIOR[o.doc].key, {})
        }
        const f0 = await save(tag + '.0-pre')
        const agent = { __agent: true, ...(o.author ? { __agentAuthor: o.author } : {}) }
        if (o.sel) row.selected = (await ok('debug_select2', o.sel)).text
        if (o.para) await ok('select_paragraph', { index: o.para[0], endIndex: o.para[1], ...agent })
        const params = { ...o.op[1], ...agent }
        if (o.find) {
          const hits = await ok('find_text_locations', { keyword: o.find, ...agent })
          const first = (hits.matches || hits.locations || [])[0]
          if (!first) throw new Error('find_text_locations: no hit for ' + o.find + ' ' + JSON.stringify(hits).slice(0, 160))
          params.anchor = first.anchorId
        }
        await ok(o.op[0], params)
        const viewAfter = (await ok('set_revision_view', {})).mode
        row.viewKept = viewAfter === view
        const f1 = await save(tag + '.1-op')
        row.op = py('judge', f0, f1, o.author || AI, o.want)
        await ok('undo', {})
        row.undo = py('same', f0, await save(tag + '.2-undo'))
        await ok('redo', {})
        row.redo = py('same', f1, await save(tag + '.3-redo'))
        row.pass = row.op.ok && row.undo.ok && row.redo.ok && row.viewKept
        if (!row.pass) {
          fs.mkdirSync(outDir, { recursive: true })
          for (const s of ['0-pre', '1-op', '2-undo', '3-redo']) fs.copyFileSync(path.join(work, `${tag}.${s}.docx`), path.join(outDir, `${tag}.${s}.docx`))
        }
      } catch (e) {
        row.pass = false; row.error = String(e && e.message || e).slice(0, 300)
        // A failed or hung command can leave the worker unusable (a reload does not bring __loExecutor back):
        // open a fresh editor so one engine hang does not fail every later row.
        try { await page.close() } catch {}
        page = await openEditor(browser)
      }
      const card = expectedFail(tag)
      if (card && row.pass) { row.xpass = card; xpass++ }
      else if (card) { row.expectFail = card; expected++ }
      else if (!row.pass) failed++
      console.log(JSON.stringify(row))
    }
  }
} finally {
  await browser.close(); server.close()
}
console.log(JSON.stringify({ summary: true, rows, failed, expectedFail: expected, xpass, worker, failDocx: failed + expected ? outDir : null }))
process.exit(failed || xpass ? 1 : 0)
