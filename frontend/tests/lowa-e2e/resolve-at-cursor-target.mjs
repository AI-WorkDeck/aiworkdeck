#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2253, real engine: the toolbar's Accept/Reject "at the cursor" (resolve_revision_at_cursor) must act only
// on a tracked change under the caret or selection, or do nothing. QA (0.94.1 and 0.94.2): in Margin view, after
// accepting the user's own deletion, putting the caret on plain text in P5 and pressing Reject rejected another
// reviewer's paragraph-mark deletion; that tracked change was silently gone from the file. Cause: with no change
// under the caret the command resolved the first change after it (#1287). The caret had stayed in P1 (QA's keys did
// not reach the canvas), so the next change was the reviewer's mark. Now the first press only selects that next change
// (Word-like); a second press resolves it.
// Rows: the caret on plain P5 text (nothing after it): Reject and Accept do nothing. Accept at the caret, then press
// again without moving: press 1 changes nothing in the file, press 2 resolves exactly the reviewer's mark.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const FILL = 40   // plain paragraphs before the case (QA's fixture: the case sits far down, P5 is the last paragraph)
const P3 = '第三段：争议提交仲裁', P4 = '第四段：本合同自签署之日起生效。', P5 = '第五段：未尽事宜另行协商。'
const REVIEWER = 'QA Reviewer'
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-resolve-at-cursor-'))
const docPath = path.join(dir, 'reviewer.docx')
execFileSync('python3', ['-I', '-c', `
import zipfile, sys
from xml.sax.saxutils import escape
paras = ['F%d：填充段落。' % i for i in range(${FILL})] + ['第一段：甲方应按期付款。', '第二段：乙方应按期交货。', '${P3}', '${P4}', '${P5}']
mark = '<w:pPr><w:rPr><w:del w:id="901" w:author="${REVIEWER}" w:date="2026-12-10T10:00:00Z"/></w:rPr></w:pPr>'
body = ''.join('<w:p>' + (mark if p == '${P3}' else '') + '<w:r><w:t xml:space="preserve">' + escape(p) + '</w:t></w:r></w:p>' for p in paras)
doc = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + body + '</w:body></w:document>'
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, docPath])

// Test-only worker action: park the caret at a paragraph/offset of the current view's model paragraphs.
const DEBUG = String.raw`
  debug_caret(p) {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    const c = text.createTextCursorByRange(para.getStart()); if (p.offset) c.goRight(p.offset, false);
    ctrl.getViewCursor().gotoRange(c, false);
    return { success: true };
  },
`
const NAMES = ['debug_caret']
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    if (!s.includes('const EXEC = {')) throw new Error('office_thread.js: anchor missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) {
    const list = NAMES.map(n => `'${n}'`).join(','), dq = NAMES.map(n => `"${n}"`).join(',')
    return Buffer.from(content.toString('utf8')
      .replace("'get_hyperlink_at_cursor'", "'get_hyperlink_at_cursor'," + list)
      .replace('"get_hyperlink_at_cursor"', '"get_hyperlink_at_cursor",' + dq), 'utf8')
  }
  return content
}
// Saved document.xml, per w:p: the paragraph-mark deletion's author and each run as [kind, author, text].
function savedParas(bytes) {
  const f = path.join(dir, 'saved.docx')
  fs.writeFileSync(f, Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)))
  return JSON.parse(execFileSync('python3', ['-I', '-c', `
import zipfile, re, sys, json
d = zipfile.ZipFile(sys.argv[1]).read('word/document.xml').decode()
out = []
for p in re.findall(r'<w:p[ >].*?</w:p>', d, re.S):
  ppr = re.search(r'<w:pPr>.*?</w:pPr>', p, re.S)
  m = re.search(r'<w:del [^>]*w:author="([^"]*)"', ppr.group(0)) if ppr else None
  runs = []
  for r in re.finditer(r'<w:del [^>]*w:author="([^"]*)"[^>/]*>(.*?)</w:del>|<w:ins [^>]*w:author="([^"]*)"[^>/]*>(.*?)</w:ins>|<w:r[ >].*?</w:r>', re.sub(r'<w:pPr>.*?</w:pPr>', '', p, flags=re.S), re.S):
    if r.group(1) is not None: runs.append(['del', r.group(1), ''.join(re.findall(r'<w:delText[^>]*>([^<]*)', r.group(2)))])
    elif r.group(3) is not None: runs.append(['ins', r.group(3), ''.join(re.findall(r'<w:t[^>]*>([^<]*)', r.group(4)))])
    else: runs.append(['live', '', ''.join(re.findall(r'<w:t[^>]*>([^<]*)', r.group(0)))])
  out.append({'mark': m.group(1) if m else None, 'runs': runs})
print(json.dumps(out, ensure_ascii=False))
`, f]).toString())
}

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ' ' + JSON.stringify(r)); return r }
  const read = async () => (await ok('get_document_text', { startParagraph: 0, maxParagraphs: 200 })).paragraphs.map(p => p.text)
  const saved = async () => savedParas((await ok('export_document', { name: 'saved.docx' })).bytes)
  const markOf = (sv) => sv.find(p => p.runs.map(r => r[2]).join('').startsWith('第三段')).mark
  const check = async (name, fn) => {
    try { await fn(); console.log('  ok  ' + name) } catch (e) { failures++; console.log('  FAIL ' + name + ': ' + String(e && e.message || e).split('\n').slice(0, 6).join(' / ')) }
  }
  for (const view of ['margin', 'balloons', 'final', 'all']) for (const accept of [true, false]) {
    await check(`${view} tracked: ${accept ? 'after accepting my deletion at the cursor' : 'no accept first (control)'}, Reject and Accept on plain P5 text do nothing`, async () => {
      assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      const p1 = (await read()).findIndex(t => t.startsWith('第一段'))
      await ok('debug_caret', { index: p1, offset: 4 }); await ok('delete_backward', {})
      if (accept) {
        await ok('debug_caret', { index: p1, offset: 3 })
        const a = await ok('resolve_revision_at_cursor', { action: 'accept' })
        assert.equal(a.success, true, 'accepting my own deletion at the caret works')
      }
      const before = await saved()
      assert.equal(markOf(before), REVIEWER, "before: the reviewer's paragraph-mark deletion is pending")
      const p5 = (await read()).findIndex(t => t.startsWith('第五段'))
      await ok('debug_caret', { index: p5, offset: P5.length - 1 })   // QA: Cmd+Down, End, Left
      for (const action of ['reject', 'accept']) {
        const r = await exec('resolve_revision_at_cursor', { action })
        assert.equal(r && r.success, false, `${action} with the caret on plain text must not resolve anything: ${JSON.stringify(r)}`)
        assert.deepEqual(await saved(), before, `${action}: the saved file is unchanged`)
      }
    })
  }
  // QA's sequence: accept my deletion at the caret, then press Reject (or Accept) without moving. The caret is on no
  // change, and the next one is the reviewer's mark. Press 1 only selects it (nothing in the file changes); press 2
  // resolves exactly that change, and nothing else. Master resolved the reviewer's mark on press 1.
  for (const view of ['margin', 'balloons', 'final', 'all']) for (const action of ['reject', 'accept']) {
    await check(`${view} tracked: accept at the caret, then ${action} without moving: press 1 only selects the reviewer's mark, press 2 ${action}s exactly it`, async () => {
      assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      const p1 = (await read()).findIndex(t => t.startsWith('第一段'))
      await ok('debug_caret', { index: p1, offset: 4 }); await ok('delete_backward', {})
      await ok('debug_caret', { index: p1, offset: 3 })
      assert.equal((await ok('resolve_revision_at_cursor', { action: 'accept' })).success, true, 'accepting my own deletion at the caret works')
      const before = await saved()
      assert.equal(markOf(before), REVIEWER, "before: the reviewer's paragraph-mark deletion is pending")
      const r1 = await exec('resolve_revision_at_cursor', { action })
      assert.equal(r1 && r1.success, false, `press 1 resolves nothing: ${JSON.stringify(r1)}`)
      assert.equal(r1.code, 'MOVED_TO_NEXT_REVISION', 'press 1 says it moved to the next change')
      assert.deepEqual(await saved(), before, "press 1: the saved file is unchanged (the reviewer's mark is untouched)")
      const r2 = await exec('resolve_revision_at_cursor', { action })
      assert.equal(r2 && r2.success, true, `press 2 resolves the selected change: ${JSON.stringify(r2)}`)
      const after = await saved()
      if (action === 'reject') {
        assert.equal(markOf(after), null, "press 2: the reviewer's mark deletion is rejected (P3 and P4 stay apart)")
        assert.equal(after.length, before.length, 'press 2: the paragraph count is unchanged')
      } else {
        assert.equal(after.length, before.length - 1, 'press 2: the mark deletion is accepted (P3 and P4 join)')
      }
      assert.ok(after.every(p => p.mark === null && p.runs.every(r => r[0] === 'live')), 'press 2: no other change was made or left')
      // The move left no undo entry: one undo gives back exactly the file before press 1 (margin views: the inline
      // undo detour must match the resolution's entry, not the accept's).
      await ok('undo', {})
      assert.deepEqual(await saved(), before, 'undo: the reviewer\'s mark is pending again, file exactly as before press 1')
    })
  }
  // The caret right on the reviewer's change still resolves it (the button keeps working where it should).
  for (const view of ['margin', 'all']) {
    await check(`${view} tracked: Reject with the caret on my own deletion rejects exactly that one`, async () => {
      assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      const p1 = (await read()).findIndex(t => t.startsWith('第一段'))
      await ok('debug_caret', { index: p1, offset: 4 }); await ok('delete_backward', {})
      await ok('debug_caret', { index: p1, offset: 3 })
      assert.equal((await ok('resolve_revision_at_cursor', { action: 'reject' })).success, true)
      const sv = await saved()
      assert.equal(markOf(sv), REVIEWER, "the reviewer's paragraph-mark deletion is untouched")
      assert.ok(sv.some(p => p.runs.map(r => r[2]).join('') === '第一段：甲方应按期付款。' && !p.runs.some(r => r[0] !== 'live')), 'P1 is back, untracked')
    })
  }
} finally {
  await browser.close(); server.close()
}
console.log(failures ? `resolve-at-cursor-target: ${failures} failed` : 'resolve-at-cursor-target: all passed')
process.exit(failures ? 1 : 0)
