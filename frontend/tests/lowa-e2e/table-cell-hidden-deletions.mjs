#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Edits inside ONE table cell must keep another reviewer's tracked deletion that the current view hides
// (dev-board#2259, follow-up of db#2244). E's probe: cell A1 = 争议提交仲{del:Other:裁}四方协商。, select 仲..四; in
// Margin/Balloons the anchor delete/replace, find_replace and table_set_cell dropped 裁 from the saved file (8/8).
// A selection across cells (A1:B1) is refused in the hidden views and changes nothing; in a document
// without tracked deletions (clean-*, grid-*) it clears every selected cell and puts the new text into the first one,
// as Word does (dev-board#2298), in one undo step (dev-board#2251).
// Judged on the saved .docx. Real engine, no model.
// Env: S_VIEWS=all,final,margin,balloons  S_OPS=<ids>  S_WORKER=<office_thread.js to serve instead of dist's>
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const OTHER = 'Other Reviewer'
const ORIG = '争议提交仲裁四方协商。', B1 = '乙方应按期交货。', GRID = ['甲一', '乙二', '丙三', '丁四', '戊五', '己六']
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-table-cell-hidden-'))
const fixture = path.join(dir, 'cell.docx'), cleanFixture = path.join(dir, 'clean.docx'), gridFixture = path.join(dir, 'grid.docx')
for (const [f, clean] of [[fixture, ''], [cleanFixture, '1'], [gridFixture, '2']]) execFileSync('python3', ['-I', '-c', `
import zipfile, sys
from xml.sax.saxutils import escape
run = lambda t: '<w:r><w:t xml:space="preserve">' + escape(t) + '</w:t></w:r>'
dl = lambda i, t: '<w:del w:id="%d" w:author="${OTHER}" w:date="2026-12-10T09:00:00Z"><w:r><w:delText>%s</w:delText></w:r></w:del>' % (i, t)
tc = lambda body: '<w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr><w:p>' + body + '</w:p></w:tc>'
tbl = ('<w:tbl><w:tblPr><w:tblW w:w="0" w:type="auto"/></w:tblPr><w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid>'
       + '<w:tr>' + tc(run('${ORIG}') if sys.argv[2] else run('争议提交仲') + dl(902, '裁') + run('四方协商。')) + tc(run('${B1}')) + '</w:tr></w:tbl>')
if sys.argv[2] == '2':   # two rows of three cells
    g = '${GRID.join(',')}'.split(',')
    tbl = ('<w:tbl><w:tblPr><w:tblW w:w="0" w:type="auto"/></w:tblPr><w:tblGrid>' + '<w:gridCol w:w="3000"/>' * 3 + '</w:tblGrid>'
           + ''.join('<w:tr>' + ''.join(tc(run(t)) for t in g[i:i + 3]) + '</w:tr>' for i in (0, 3)) + '</w:tbl>')
doc = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>'
       + '<w:p>' + run('第一段：甲方应按期付款。') + '</w:p>' + tbl + '<w:p>' + run('第三段：未尽事宜另行协商。') + '</w:p></w:body></w:document>')
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, f, clean])

// Saved .docx: per table cell, runs [kind, author, text].
function savedCells(bytes) {
  const f = path.join(dir, 'saved.docx')
  fs.writeFileSync(f, Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)))
  return JSON.parse(execFileSync('python3', ['-I', '-c', `
import zipfile, re, sys, json
d = zipfile.ZipFile(sys.argv[1]).read('word/document.xml').decode()
out = []
for c in re.findall(r'<w:tc>.*?</w:tc>', d, re.S):
  runs = []
  for r in re.finditer(r'<w:del [^>]*w:author="([^"]*)"[^>/]*>(.*?)</w:del>|<w:ins [^>]*w:author="([^"]*)"[^>/]*>(.*?)</w:ins>|<w:r[ >].*?</w:r>', re.sub(r'<w:(p|tc)Pr>.*?</w:(p|tc)Pr>', '', c, flags=re.S), re.S):
    if r.group(1) is not None: runs.append(['del', r.group(1), ''.join(re.findall(r'<w:delText[^>]*>([^<]*)', r.group(2)))])
    elif r.group(3) is not None: runs.append(['ins', r.group(3), ''.join(re.findall(r'<w:t[^>]*>([^<]*)', r.group(4)))])
    else: runs.append(['live', '', ''.join(re.findall(r'<w:t[^>]*>([^<]*)', r.group(0)))])
  out.append([x for x in runs if x[2]])
print(json.dumps(out, ensure_ascii=False))
`, f]).toString())
}
const fmt = (cs) => cs.map(c => c.map(r => r[0] === 'live' ? r[2] : `{${r[0]}:${r[1]}:${r[2]}}`).join('')).join(' | ')
const textOf = (c, kind, author) => c.filter(r => r[0] === kind && (author == null || r[1] === author)).map(r => r[2]).join('')
const acceptAll = (c) => c.filter(r => r[0] !== 'del').map(r => r[2]).join('')
const rejectAll = (c) => c.filter(r => r[0] !== 'ins').map(r => r[2]).join('')

function kept(cs) {
  assert.equal(cs.length, 2, 'still two cells')
  assert.equal(textOf(cs[0], 'del', OTHER), '裁', "A1: the other reviewer's deleted 裁 kept under their name")
  assert.equal(fmt([cs[1]]), B1, 'B1 untouched')
  assert.equal(rejectAll(cs[0]), ORIG, 'reject all = the original cell')
}
// a selection edit of 仲..四: only 仲 and 四 leave the live text, replacement (if any) is a tracked insertion
function judge(cs, ins) {
  kept(cs)
  assert.equal(textOf(cs[0], 'live'), '争议提交方协商。', 'A1 live text: only 仲 and 四 removed')
  assert.equal(cs[0].filter(r => r[0] === 'del' && r[1] !== OTHER).map(r => r[2]).join(''), '仲四', 'the user/AI deletion is exactly 仲 + 四')
  assert.equal(textOf(cs[0], 'ins'), ins, 'tracked insertion')
}
// a selection edit of 仲裁四 in the clean table (no tracked change before): accept/reject must be exact (dev-board#2268)
function judgeClean(cs, ins) {
  assert.equal(cs.length, 2, 'still two cells')
  assert.equal(fmt([cs[1]]), B1, 'B1 untouched')
  assert.equal(acceptAll(cs[0]), '争议提交' + ins + '方协商。', 'accept all = the selection replaced')
  assert.equal(rejectAll(cs[0]), ORIG, 'reject all = the original cell')
}
function judgeCells(cs, ins) {
  assert.equal(cs.length, 2, 'still two cells')
  assert.deepEqual(cs.map(acceptAll), [ins, ''], 'accept all = the new text in A1, B1 empty')
  assert.deepEqual(cs.map(rejectAll), [ORIG, B1], 'reject all = the original cells')
}
// the cells of gridFixture: `cleared` = indexes of the selected cells, the first one takes the new text
function judgeGrid(cs, ins, cleared) {
  assert.equal(cs.length, 6, 'still six cells')
  assert.deepEqual(cs.map(acceptAll), GRID.map((t, i) => cleared.includes(i) ? (i === cleared[0] ? ins : '') : t), 'accept all = only the selected cells changed')
  assert.deepEqual(cs.map(rejectAll), GRID, 'reject all = the original cells')
}
// table_set_cell rewrites the whole cell: the redline may be coarse, accept/reject must be exact
function judgeRewrite(cs, want) {
  kept(cs)
  assert.equal(acceptAll(cs[0]), want, 'accept all = the requested cell text')
}

const DEBUG = String.raw`
  debug_select_text(p) {   // p.cells: a table-cell selection (as a mouse drag across cells makes); else from the first
    // p.from hit's start to the first p.to hit's end. In a cell the view cursor's getString() is '' (engine), so the
    // selected text is read from the controller's selection.
    if (p.cells) { ctrl.select(xModel.getTextTables().getByIndex(0).getCellRangeByName(p.cells)); return { success: true, selected: p.cells } }
    const sd = xModel.createSearchDescriptor(); sd.setSearchString(p.from); const a = xModel.findFirst(sd);
    sd.setSearchString(p.to); const b = xModel.findFirst(sd);
    const vc = ctrl.getViewCursor(); vc.gotoRange(a.getStart(), false); vc.gotoRange(b.getEnd(), true);
    return { success: true, selected: String(ctrl.getSelection().getByIndex(0).getString()) };
  },
`
const WORKER = process.env.S_WORKER ? fs.readFileSync(process.env.S_WORKER) : null
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = (WORKER || content).toString('utf8')
    if (!s.includes('const EXEC = {')) throw new Error('office_thread.js: anchor missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) {
    return Buffer.from(content.toString('utf8').replace("'get_hyperlink_at_cursor'", "'get_hyperlink_at_cursor','debug_select_text'")
      .replace('"get_hyperlink_at_cursor"', '"get_hyperlink_at_cursor","debug_select_text"'), 'utf8')
  }
  return content
}

// [id, select [from,to] or null, run(h) -> result, judge(cells)]
const R = '【改】', NEW = '争议提交【改】方协商。'
const IN = ['仲', '四'], ACROSS = 'A1:B1'
const OPS = [
  ['anchor-del', IN, async (h) => h.ok('replace_at_position', { anchor: await h.pointer(), newText: '', __agent: true }), (c) => judge(c, '')],
  ['anchor-repl', IN, async (h) => h.ok('replace_at_position', { anchor: await h.pointer(), newText: R, __agent: true }), (c) => judge(c, R)],
  ['delete_selection', IN, async (h) => h.ok('delete_selection', {}), (c) => judge(c, '')],
  ['replace_selection', IN, async (h) => h.ok('replace_selection', { text: R }), (c) => judge(c, R)],
  ['cut', IN, async (h) => h.ok('delete_backward', { clipboard: true }), (c) => judge(c, '')],
  ['find_replace', IN, async (h) => h.exec('find_replace', { findText: '仲四', replaceText: R, replaceAll: true }), (c) => judge(c, R)],
  ['table_set_cell', null, async (h) => h.ok('table_set_cell', { tableIndex: 0, cell: 'A1', text: NEW }), (c) => judgeRewrite(c, NEW)],
  // across cells: refused (file unchanged) in hidden views; in All Markup the engine keeps the deletion
  ['x-delete_selection', ACROSS, async (h) => h.exec('delete_selection', {}), null],
  ['x-replace_selection', ACROSS, async (h) => h.exec('replace_selection', { text: R }), null],
  ['x-cut', ACROSS, async (h) => h.exec('delete_backward', { clipboard: true }), null],
  // a clean table (no tracked change at all): the same cross-cell edits are not refused (E review of #2299, M1)
  // and, as in Word, clear every selected cell and put the new text into the first one (dev-board#2298)
  ['clean-x-delete_selection', ACROSS, async (h) => h.ok('delete_selection', {}), (c) => judgeCells(c, '')],
  ['clean-x-replace_selection', ACROSS, async (h) => h.ok('replace_selection', { text: R }), (c) => judgeCells(c, R)],
  ['clean-x-paste', ACROSS, async (h) => h.ok('replace_selection', { text: R, clipboard: true }), (c) => judgeCells(c, R)],
  ['clean-x-type', ACROSS, async (h) => h.ok('insert_at_cursor', { text: R, replaceSelection: true }), (c) => judgeCells(c, R)],
  ['clean-x-cut', ACROSS, async (h) => h.ok('delete_backward', { clipboard: true }), (c) => judgeCells(c, '')],
  ['clean-x-untracked-replace', ACROSS, async (h) => { await h.ok('set_track_changes', { on: false }); return h.ok('replace_selection', { text: R }) },
    (c) => assert.equal(fmt(c), R + ' | ', 'A1 holds the new text, B1 is empty, nothing tracked')],
  ['grid-row-replace_selection', 'A1:C1', async (h) => h.ok('replace_selection', { text: R }), (c) => judgeGrid(c, R, [0, 1, 2])],
  ['grid-rows-type', 'A1:B2', async (h) => h.ok('insert_at_cursor', { text: R, replaceSelection: true }), (c) => judgeGrid(c, R, [0, 1, 3, 4])],
  ['grid-rows-delete_selection', 'B1:C2', async (h) => h.ok('delete_selection', {}), (c) => judgeGrid(c, '', [1, 2, 4, 5])],
  // inside one cell of the clean table: the AI selection edits act on the selection (dev-board#2268)
  ['clean-delete_selection', IN, async (h) => h.ok('delete_selection', {}), (c) => judgeClean(c, '')],
  ['clean-replace_selection', IN, async (h) => h.ok('replace_selection', { text: R }), (c) => judgeClean(c, R)],
]
const VIEWS_ALL = ['all', 'final', 'margin', 'balloons']
const EXPECTED_FAIL = new Set()
const VIEWS = process.env.S_VIEWS ? process.env.S_VIEWS.split(',') : VIEWS_ALL
const ONLY = process.env.S_OPS ? new Set(process.env.S_OPS.split(',')) : null

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0, undoFails = 0
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ' ' + JSON.stringify(r)); return r }
  const pointer = async () => { const r = await ok('get_ai_pointer', {}); assert.equal(r.kind, 'selection'); assert.ok(r.anchorId, 'pointer anchor'); return r.anchorId }
  const saved = async () => savedCells((await ok('export_document', { name: 'saved.docx' })).bytes)
  const h = { exec, ok, pointer }
  for (const view of VIEWS) for (const [id, sel, run, check] of OPS) {
    if (ONLY && !ONLY.has(id)) continue
    const name = `${view} ${id}`
    try {
      const doc = id.startsWith('grid-') ? gridFixture : id.startsWith('clean-') ? cleanFixture : fixture
      assert.equal((await exec('load_document', { name: path.basename(doc), bytes: Array.from(fs.readFileSync(doc)) })).kind, 'writer')
      await ok('set_track_changes', { on: true })
      await ok('set_revision_view', { mode: view })
      await ok('get_document_text', { startParagraph: 0, maxParagraphs: 50 })
      const selected = sel ? (await ok('debug_select_text', typeof sel === 'string' ? { cells: sel } : { from: sel[0], to: sel[1] })).selected : ''
      const before = await saved()
      const r = await run(h)
      const after = await saved()
      try {
        if (r && r.success === false && check) {   // an in-cell refusal is fine only when nothing changed
          assert.equal(fmt(after), fmt(before), 'refused, so the file must be unchanged')
          console.log(`  ok  ${name}: refused, file unchanged (${String(r.message || '').slice(0, 50)})`)
          continue
        }
        if (check && fmt(after) === fmt(before) && id === 'find_replace' && view === 'all') {   // 仲四 not contiguous there
          console.log(`  ok  ${name}: nothing found (裁 shown between), file unchanged`); continue
        }
        if (!check) {   // across cells
          if (r && r.success === false) {
            assert.equal(fmt(after), fmt(before), 'refused, so the file must be unchanged')
            console.log(`  ok  ${name}: refused (${r.code || ''}), file unchanged`)
          } else {
            // Final keeps the deletions in the model (dev-board#2237), so it edits like All Markup; margin views refuse
            assert.ok(view === 'all' || view === 'final', `not refused in ${view}: ${JSON.stringify(r).slice(0, 120)}`)
            assert.equal(textOf(after[0], 'del', OTHER), '裁', "A1: the other reviewer's deleted 裁 kept under their name")
            console.log(`  ok  ${name}: engine edit, 裁 kept | saved: ${fmt(after)}`)
          }
          continue
        }
        assert.notEqual(r && r.success, false, JSON.stringify(r))
        check(after)
      } catch (e) { e.message += ` | selected '${selected}' | saved: ${fmt(after)} | pre: ${fmt(before)}`; throw e }
      // one undo must give the pre-op file back (dev-board#2251)
      try {
        await ok('undo', {})
        assert.equal(fmt(await saved()), fmt(before))
      } catch (e) { undoFails++; console.log(`  UNDO-DIFF ${name}: ${e.message.split('\n').slice(0, 3).join(' / ')}`) }
      if (EXPECTED_FAIL.has(name)) { failures++; console.log(`  XPASS ${name}: remove it from EXPECTED_FAIL`); continue }
      console.log(`  ok  ${name} | saved: ${fmt(after)}`)
    } catch (e) {
      if (EXPECTED_FAIL.has(name)) { console.log(`  expected-fail ${name}: ${e.message.split('\n')[0].slice(0, 120)}`); continue }
      failures++
      console.log(`  FAIL ${name}: ${e.message.split('\n').slice(0, 8).join(' / ')}`)
    }
  }
} finally {
  await browser.close().catch(() => {})
  server.close()
}
console.log(failures ? `table-cell-hidden-deletions: ${failures} failed (undo diffs: ${undoFails})` : `table-cell-hidden-deletions: all passed (undo diffs: ${undoFails})`)
process.exit(failures || undoFails ? 1 : 0)
