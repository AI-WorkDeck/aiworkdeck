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
// Exit 1 when a row fails outside EXPECTED_FAIL (or in a part its entry does not allow), or a listed row passes (XPASS);
// one JSON line per row on stdout.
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
  // Final hides the other reviewer's deleted mark, so the text shown is 仲裁第四 and the edit is exactly 。 and 条 (#2320 review fix)
  { id: 'J-sel-repl', doc: 'J', sel: { a: J3, ao: P3.length - 2, b: J4, bo: 2 }, op: ['replace_selection', { text: '仲裁。第四条' }], want: '仲裁。第四条', wantFinal: '。条' },
  { id: 'J-para-del', doc: 'J', para: [J3, J4], op: ['delete_selection', {}], want: '' },
  { id: 'J-anchor-repl', doc: 'J', find: '争议提交仲裁', op: ['replace_at_position', { newText: '争议提交北京仲裁委员会仲裁' }], want: '北京仲裁委员会' },
  { id: 'J-mcp-apply', doc: 'J', find: '争议提交仲裁', author: MCP, op: ['replace_at_position', { newText: '争议提交上海仲裁委员会仲裁' }], want: '上海仲裁委员会' },
  { id: 'T-mid-del', doc: 'T', sel: { a: 0, ao: 3, b: 1, bo: 3 }, op: ['delete_selection', {}], want: '' },
  { id: 'T-mid-repl', doc: 'T', sel: { a: 0, ao: 3, b: 1, bo: 3 }, op: ['replace_selection', { text: '【AI改写】' }], want: '【AI改写】' },
  { id: 'T-three-del', doc: 'T', sel: { a: 0, ao: 3, b: 2, bo: 3 }, op: ['delete_selection', {}], want: '' },
  { id: 'T-para-del', doc: 'T', para: [0, 1], op: ['delete_selection', {}], want: '' },
  { id: 'T-anchor-in-ins', doc: 'T', find: '补充约定第1项', op: ['replace_at_position', { newText: '补充约定第一项' }], want: '一' },
  { id: 'T-mcp-apply', doc: 'T', find: '补充约定第4项', author: MCP, op: ['replace_at_position', { newText: '补充约定第四项' }], want: '四' },
  // The AI's default edit tool (doc_replace_at_anchor -> replace_at_position; 118 of ~300 range edits in QA/eval logs,
  // 2026-12-11) over multi-paragraph ranges. ptr: the anchor is the chat's pointer over the user's selection
  // (get_ai_pointer, the "改这里" path). J-anc-* is Q's AI-3 shape: 裁 + the hidden P3 mark + 第.
  { id: 'J-anc-del', doc: 'J', sel: { a: J3, ao: P3.length - 1, b: J4, bo: 1 }, ptr: true, op: ['replace_at_position', { newText: '' }], want: '' },
  { id: 'J-anc-repl', doc: 'J', sel: { a: J3, ao: P3.length - 1, b: J4, bo: 1 }, ptr: true, op: ['replace_at_position', { newText: '裁。第' }], want: '。' },
  { id: 'T-mid-anc-del', doc: 'T', sel: { a: 0, ao: 3, b: 1, bo: 3 }, ptr: true, op: ['replace_at_position', { newText: '' }], want: '' },
  { id: 'T-mid-anc-repl', doc: 'T', sel: { a: 0, ao: 3, b: 1, bo: 3 }, ptr: true, op: ['replace_at_position', { newText: '【AI改写】' }], want: '【AI改写】' },
  { id: 'T-three-anc-del', doc: 'T', sel: { a: 0, ao: 3, b: 2, bo: 3 }, ptr: true, op: ['replace_at_position', { newText: '' }], want: '' },
  { id: 'T-para-anc-del', doc: 'T', para: [0, 1], ptr: true, op: ['replace_at_position', { newText: '' }], want: '' },
  // doc_find_replace (27): a match that runs from plain text into another reviewer's insertion; and a plain match on J.
  { id: 'T-fr-span', doc: 'T', op: ['find_replace', { findText: '造成的损失。（补充约定第1项）', replaceText: '造成的损失（补充约定第一项）', replaceAll: false }], want: '一' },
  { id: 'J-fr', doc: 'J', op: ['find_replace', { findText: '争议提交仲裁', replaceText: '争议提交北京仲裁委员会仲裁', replaceAll: false }], want: '北京仲裁委员会' },
  // doc_modify_paragraph (18): rewrite a paragraph that holds other reviewers' changes; J3 is the paragraph whose
  // mark is deleted (Final/Margin show it joined with J4). newText is built from what the AI would read back.
  { id: 'T-modpara', doc: 'T', mod: { index: 0, from: '守约方', to: '守约一方' }, want: '一' },
  { id: 'J-modpara', doc: 'J', mod: { index: J3, from: '争议提交仲裁', to: '争议提交仲裁委员会仲裁' }, want: '委员会' },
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
if (process.env.AI_REDLINE_WORKER && !fs.existsSync(worker)) { console.error('AI_REDLINE_WORKER not found: ' + worker); process.exit(2) }
const views = (process.env.AI_REDLINE_VIEWS || 'all,final,margin,balloons').split(',')
const only = process.env.AI_REDLINE_OPS ? new Set(process.env.AI_REDLINE_OPS.split(',')) : null
const pres = (process.env.AI_REDLINE_PRE || 'clean,mixed').split(',')
const docs = { J: await joinedDocx(), T: tracked }
const server = await startServer({ patchServed, extraFiles: { '/office_thread.js': worker } })
const browser = await launchBrowser(await loadPuppeteer())
// Known failures on master 45f07f119 (2026-12-11), narrowed after #2293 (3295d5cd1), keyed by card. Strict: a listed row that fails is reported as
// expected (expectFail), a listed row that PASSES is XPASS and fails the run, so the fix PR must delete its line here.
const EXPECTED_FAIL = [
  // [card, row pattern, parts the card explains]; any other failing part is unexpected.
  // margin/balloons: the edit itself is fixed (#2293, 3295d5cd1: the other reviewer's hidden w:del is kept); undo after
  // it still fails there ('nothing to undo' or a wrong undo), as on master. 'op' is no longer allowed.
  ['dev-board#2244', /^T-(mid-del|mid-repl|para-del|three-del|mid-anc-del|mid-anc-repl|para-anc-del|three-anc-del)\.(margin|balloons)\./, ['undo', 'redo', 'undo-error']],
  // undo/redo of a multi-paragraph edit over existing redlines: redo hangs in margin/balloons, undo hangs or corrupts
  ['dev-board#2237', /^J-(sel-del|sel-repl|para-del)\.(margin|balloons)\./, ['hang', 'redo-error']],
  // all/final: fixed by dev-board#2305 (AI writes by anchor or selection keep the model intact under layout hiding)
  // margin/balloons, anchor route: the AI edit takes over another reviewer's hidden paragraph-mark deletion
  ['dev-board#2234', /^J-anc-(del|repl)\.(margin|balloons)\./, ['op', 'hang', 'redo-error']],
]
const INTACT_OPS = new Set(['replace_at_position', 'replace_selection', 'delete_selection'])
const expectedFail = (tag) => EXPECTED_FAIL.find(([, re]) => re.test(tag)) || null
// Which parts of a row failed: op / undo / redo (judge), undo-error / redo-error (the command failed), hang (editor
// timeout), error (anything else thrown), view (the revision view changed). A listed row only counts as expected when
// every failing part is one its entry allows, so a fix that repairs the op but breaks undo shows up as unexpected.
function failingParts(row) {
  const parts = []
  for (const k of ['op', 'undo', 'redo']) if (row[k] && !row[k].ok) parts.push(k)
  if (row.viewKept === false) parts.push('view')
  if (row.route === false) parts.push('route')
  if (row.error) {
    if (/等待编辑器结果超时|timed? ?out/i.test(row.error)) parts.push('hang')
    else if (/^undo:/.test(row.error)) parts.push('undo-error')
    else if (/^redo:/.test(row.error)) parts.push('redo-error')
    else parts.push('error')
  }
  return parts
}
let failed = 0, rows = 0, expected = 0, xpass = 0
try {
  let page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(a + ': ' + JSON.stringify(r).slice(0, 200)); return r }
  const save = async (name) => { const f = path.join(work, name + '.docx'); const r = await ok('export_document', { name: 'x.docx' }); fs.writeFileSync(f, Buffer.from(Object.values(r.bytes))); if (process.env.AI_REDLINE_KEEP) { fs.mkdirSync(process.env.AI_REDLINE_KEEP, { recursive: true }); fs.copyFileSync(f, path.join(process.env.AI_REDLINE_KEEP, name + '.docx')) } return f }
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
        let pointer = null
        if (o.ptr) {
          pointer = await ok('get_ai_pointer', {})
          if (!pointer.anchorId) throw new Error('get_ai_pointer: no anchor ' + JSON.stringify(pointer).slice(0, 160))
          row.selected = row.selected ?? pointer.selectionText
        }
        let opCall = o.op
        if (o.mod) {
          const cur = (await ok('get_paragraph', { index: o.mod.index, ...agent })).text || ''
          if (!cur.includes(o.mod.from)) throw new Error('modify_paragraph: read-back lacks ' + o.mod.from + ': ' + cur.slice(0, 120))
          opCall = ['modify_paragraph', { index: o.mod.index, newText: cur.replace(o.mod.from, o.mod.to) }]
        }
        const params = { ...opCall[1], ...agent }
        if (pointer) params.anchor = pointer.anchorId
        if (o.find) {
          const hits = await ok('find_text_locations', { keyword: o.find, ...agent })
          const first = (hits.matches || hits.locations || [])[0]
          if (!first) throw new Error('find_text_locations: no hit for ' + o.find + ' ' + JSON.stringify(hits).slice(0, 160))
          params.anchor = first.anchorId
        }
        // dev-board#2305: which route the write took. Anchor/selection writes in all/final keep the model intact (no
        // model-route write); a paragraph-number write over J's deletion across a paragraph mark keeps today's route.
        const routeWrites = async () => (await ok('debug_revisions', {})).agentModelRouteWrites?.total ?? null
        const route0 = await routeWrites()
        const res = await exec(opCall[0], params)
        const routed = route0 == null ? null : (await routeWrites()) - route0
        row.modelRouteWrites = routed
        if (routed != null && (view === 'all' || view === 'final')) {
          if (INTACT_OPS.has(opCall[0]) && !(opCall[0] === 'replace_selection' && view === 'all')) row.route = routed === 0
          else if (opCall[0] === 'replace_selection' && view === 'all') row.route = routed > 0
          else if (opCall[0] === 'modify_paragraph' && o.doc === 'J') row.route = routed > 0
        }
        row.result = JSON.stringify(res).slice(0, 200)
        const viewAfter = (await ok('set_revision_view', {})).mode
        row.viewKept = viewAfter === view
        const f1 = await save(tag + '.1-op')
        // A refusal (or nothing found) is safe only if the saved document is untouched.
        if (!res || res.success === false || res.total === 0 || res.replaced === 0) {
          row.refused = JSON.stringify(res).slice(0, 200)
          row.op = py('same', f0, f1)
          row.undo = row.redo = { ok: true, problems: [] }
          row.pass = row.op.ok && row.viewKept
          if (!row.pass) {
            fs.mkdirSync(outDir, { recursive: true })
            for (const s of ['0-pre', '1-op']) fs.copyFileSync(path.join(work, `${tag}.${s}.docx`), path.join(outDir, `${tag}.${s}.docx`))
          }
          throw Object.assign(new Error('refused'), { refusal: true })
        }
        row.op = py('judge', f0, f1, o.author || AI, (view === 'final' && o.wantFinal) || o.want)
        await ok('undo', {})
        row.undo = py('same', f0, await save(tag + '.2-undo'))
        await ok('redo', {})
        row.redo = py('same', f1, await save(tag + '.3-redo'))
        row.pass = row.op.ok && row.undo.ok && row.redo.ok && row.viewKept && row.route !== false
        if (!row.pass) {
          fs.mkdirSync(outDir, { recursive: true })
          for (const s of ['0-pre', '1-op', '2-undo', '3-redo']) fs.copyFileSync(path.join(work, `${tag}.${s}.docx`), path.join(outDir, `${tag}.${s}.docx`))
        }
      } catch (e) {
        if (e && e.refusal) { /* judged above */ } else {
        row.pass = false; row.error = String(e && e.message || e).slice(0, 300)
        // A failed or hung command can leave the worker unusable (a reload does not bring __loExecutor back):
        // open a fresh editor so one engine hang does not fail every later row.
        try { await page.close() } catch {}
        page = await openEditor(browser)
        }
      }
      const entry = expectedFail(tag)
      if (!row.pass) row.failing = failingParts(row)
      if (entry && row.pass) { row.xpass = entry[0]; xpass++ }
      else if (entry && row.failing.every(x => (entry[2] || []).includes(x))) { row.expectFail = entry[0]; expected++ }
      else if (!row.pass) { if (entry) row.unexpectedParts = row.failing.filter(x => !(entry[2] || []).includes(x)); failed++ }
      console.log(JSON.stringify(row))
    }
  }
} finally {
  await browser.close(); server.close()
}
console.log(JSON.stringify({ summary: true, rows, failed, expectedFail: expected, xpass, worker, failDocx: failed + expected ? outDir : null }))
process.exit(failed || xpass ? 1 : 0)
