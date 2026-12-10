#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2169 (c1), real engine: a collapsed Backspace/Delete inside one body paragraph keeps the paragraph index
// (no ~450 ms rebuild for the next reader); a Backspace at a model paragraph start keeps the full invalidation even
// when Final view shows that spot mid-paragraph, because the previous paragraph mark is a hidden tracked deletion
// (lane A's trap). After every key the AI read and a write by paragraph number land on the right paragraph.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-final-view-delete-index-'))
const basePath = path.join(dir, 'base.docx')
execFileSync('python3', ['-I', '-c', `
import zipfile, sys
from xml.sax.saxutils import escape
paras = ['第一段：甲方应按期付款。', '第二段：乙方应按期交货。', '第三段：争议提交仲裁', '第四段：本合同自签署之日起生效。', '第五段：未尽事宜另行协商。']
body = ''.join('<w:p><w:r><w:t xml:space="preserve">' + escape(p) + '</w:t></w:r></w:p>' for p in paras)
doc = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + body + '</w:body></w:document>'
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, basePath])

// Test-only worker actions: delete paragraph 3's mark alone (tracked: Final view shows 3+4 merged), park the view
// cursor at a model paragraph/offset, and report whether the paragraph index object survived since the last mark.
const DEBUG = String.raw`
  debug_delete_mark_after(p) {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    xModel.setPropertyValue('RecordChanges', true);
    const c = text.createTextCursorByRange(para.getEnd()); c.goRight(1, true); c.setString('');
    return { success: true };
  },
  debug_caret(p) {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    const c = text.createTextCursorByRange(para.getStart()); if (p.offset) c.goRight(p.offset, false);
    ctrl.getViewCursor().gotoRange(c, false);
    return { success: true };
  },
  debug_spanning() { spanningDeletionCache = { model: null, revision: -1, value: false }; return { success: true, value: hasParagraphSpanningDeletion() }; },
  debug_index_mark() { self.__ixMark = paraIndex.ranges; return { success: true, built: !!paraIndex.ranges }; },
  debug_index_kept() { return { success: true, kept: !!paraIndex.ranges && paraIndex.ranges === self.__ixMark, revision: reviewRevision }; },
`
const NAMES = ['debug_spanning', 'debug_delete_mark_after', 'debug_caret', 'debug_index_mark', 'debug_index_kept']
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

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ' ' + JSON.stringify(r)); return r }
  assert.equal((await exec('load_document', { name: 'base.docx', bytes: Array.from(fs.readFileSync(basePath)) })).kind, 'writer')
  await ok('set_track_changes', { on: true })
  await ok('set_revision_view', { mode: 'final' })
  const read = async () => (await ok('get_document_text', { startParagraph: 0, maxParagraphs: 50 })).paragraphs.map(p => p.text)

  // (1) Final view, no merged paragraphs: a tracked in-paragraph Backspace/Delete keeps the index, reads stay right.
  assert.equal((await read()).length, 5, 'a reader builds the Final-view index')
  await ok('debug_caret', { index: 0, offset: 5 })
  assert.equal((await ok('debug_index_mark')).built, true)
  const rev0 = (await ok('debug_index_kept')).revision
  await ok('delete_backward')
  const k1 = await ok('debug_index_kept')
  assert.equal(k1.kept, true, 'in-paragraph Backspace keeps the paragraph index')
  assert.ok(k1.revision > rev0, 'the review revision still moves')
  await read()
  await ok('debug_caret', { index: 1, offset: 4 })
  assert.equal((await ok('debug_index_mark')).built, true)
  await ok('delete_forward')
  assert.equal((await ok('debug_index_kept')).kept, true, 'in-paragraph Delete keeps the paragraph index')
  const r1 = await read()
  console.log(JSON.stringify({ r1 }))
  assert.deepEqual(r1, ['第一段：方应按期付款。', '第二段：方应按期交货。', '第三段：争议提交仲裁', '第四段：本合同自签署之日起生效。', '第五段：未尽事宜另行协商。'])
  // A write by paragraph number goes through the kept index and lands on the right paragraph.
  await ok('modify_paragraph', { index: 3, newText: '第四段：本合同自双方签署之日起生效。', __agent: true })
  const r1w = await read()
  console.log(JSON.stringify({ r1w }))
  assert.deepEqual(r1w, ['第一段：方应按期付款。', '第二段：方应按期交货。', '第三段：争议提交仲裁', '第四段：本合同自双方签署之日起生效。', '第五段：未尽事宜另行协商。'])

  // (1b) A deleted paragraph mark merges paragraphs 3 and 4 in Final view. Now an in-paragraph delete takes the full
  // path: kept, the merged paragraph's cached object read '' after the next tracked deletion.
  await ok('debug_delete_mark_after', { index: 2 })
  const seen = await read()
  console.log(JSON.stringify({ seen }))
  assert.equal(seen[2], '第三段：争议提交仲裁第四段：本合同自双方签署之日起生效。', 'Final view shows paragraphs 3 and 4 merged')
  await ok('debug_caret', { index: 0, offset: 6 })
  assert.equal((await ok('debug_index_mark')).built, true)
  await ok('delete_backward')
  assert.equal((await ok('debug_index_kept')).kept, false, 'merged view: in-paragraph Backspace keeps the full invalidation')
  const r1b = await read()
  console.log(JSON.stringify({ r1b }))
  assert.equal(r1b[0], '第一段：方按期付款。') // Final view: hidden 甲 is out of the model, offset 6 is after 应
  for (let i = 1; i < seen.length; i++) assert.equal(r1b[i], seen[i], `paragraph ${i} reads as before`)

  // (2) Backspace at a paragraph start: full invalidation, no text lost.
  await read()
  await ok('debug_caret', { index: 3, offset: 0 })
  assert.equal((await ok('debug_index_mark')).built, true)
  await ok('delete_backward')
  assert.equal((await ok('debug_index_kept')).kept, false, 'Backspace at a paragraph start keeps the full invalidation')
  const r2 = await read()
  console.log(JSON.stringify({ r2 }))
  assert.equal(r2.join(''), r1b.join(''), 'joining paragraphs removes only the break')

  // (3) Merged Final view: an in-paragraph delete takes the full path and a write by paragraph number lands right.
  await ok('set_revision_view', { mode: 'all' })
  await ok('set_revision_view', { mode: 'final' })
  const before = await read()
  const last = before.length - 1
  console.log(JSON.stringify({ before, hiddenJoin: (await ok('debug_spanning')).value }))
  await ok('debug_caret', { index: 0, offset: 3 })
  assert.equal((await ok('debug_index_mark')).built, true)
  await ok('delete_forward')
  const k3 = await ok('debug_index_kept')
  assert.equal(k3.kept, false, 'merged view: full path')
  await ok('modify_paragraph', { index: last, newText: '末段：双方另行协商。', __agent: true })
  const r3 = await read()
  console.log(JSON.stringify({ k3, r3 }))
  assert.equal(r3[last], '末段：双方另行协商。')
  assert.equal(r3[0], before[0].slice(0, 3) + before[0].slice(4))
  for (let i = 1; i < last; i++) assert.equal(r3[i], before[i], `paragraph ${i} must be untouched`)
  console.log(JSON.stringify({ pass: 1, fail: 0 }))
} finally {
  await browser.close()
  server.close()
}
