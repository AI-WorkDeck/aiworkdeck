#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2209, real engine: in Final view with changes tracked, Backspace/Delete in a paragraph that ends in a
// tracked-deleted (hidden) paragraph mark used to do nothing. The worker runs that key in the inline view and comes
// back. Every key here goes through the worker's own delete_backward/delete_forward, like the editor's keyboard.
// Asserts, per key: exactly the expected visible character is gone, the mark deletion is still pending (All Markup
// shows the two paragraphs), the view is back where it was, the caret line did not jump, and the comment survives.
// Margin view must stay untouched: an earlier caret-based version deleted two characters there.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const FILL = 80   // paragraphs before the case, so the caret sits far down a scrolled page
const P3 = '第三段：争议提交仲裁', P4 = '第四段：本合同自签署之日起生效。', P5 = '第五段：未尽事宜另行协商。'
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-final-view-joined-delete-'))
const basePath = path.join(dir, 'base.docx')
execFileSync('python3', ['-I', '-c', `
import zipfile, sys
from xml.sax.saxutils import escape
paras = ['F%d：填充段落，用来把案例推到页面下方。' % i for i in range(${FILL})] + ['第一段：甲方应按期付款。', '第二段：乙方应按期交货。', '${P3}', '${P4}', '${P5}']
body = ''.join('<w:p><w:r><w:t xml:space="preserve">' + escape(p) + '</w:t></w:r></w:p>' for p in paras)
doc = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + body + '</w:body></w:document>'
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, basePath])

// Test-only worker actions: delete one paragraph's mark alone as a tracked change, and park the caret at a model
// paragraph/offset (paragraph numbers count model paragraphs of the current view).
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
  debug_detours() { return { success: true, n: self.__detours || 0 }; },
`
const NAMES = ['debug_delete_mark_after', 'debug_caret', 'debug_detours']
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    if (!s.includes('const EXEC = {')) throw new Error('office_thread.js: anchor missing')
    if (!s.includes('function deleteInline(target, fn) {')) throw new Error('office_thread.js: deleteInline missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG)
      .replace('function deleteInline(target, fn) {', 'function deleteInline(target, fn) {\n  self.__detours = (self.__detours || 0) + 1;'), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) {
    const list = NAMES.map(n => `'${n}'`).join(','), dq = NAMES.map(n => `"${n}"`).join(',')
    return Buffer.from(content.toString('utf8')
      .replace("'get_hyperlink_at_cursor'", "'get_hyperlink_at_cursor'," + list)
      .replace('"get_hyperlink_at_cursor"', '"get_hyperlink_at_cursor",' + dq), 'utf8')
  }
  return content
}

const J = FILL + 2   // the joined paragraph (P3 + hidden mark + P4) in Final/Margin view; P3 in All Markup
// [tag, model offset in the joined paragraph, forward, expected joined text after the key]
const ROWS = [
  ['R1 Backspace mid-P3', 6, false, '第三段：争提交仲裁' + P4],
  ['R2 Delete mid-P3', 6, true, '第三段：争议交仲裁' + P4],
  ['R1b Backspace at P3 end', 9, false, '第三段：争议提交裁' + P4],
  ['R3 Delete just before the hidden mark', 10, true, P3 + '四段：本合同自签署之日起生效。'],
  ['R4 Backspace just after the hidden mark', 10, false, '第三段：争议提交仲' + P4],
  ['R11 Backspace mid-P4 part', 13, false, P3 + '第四：本合同自签署之日起生效。'],
]

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ' ' + JSON.stringify(r)); return r }
  const read = async () => (await ok('get_document_text', { startParagraph: 0, maxParagraphs: 200 })).paragraphs.map(p => p.text)
  const caretY = async () => { const r = await ok('get_cursor_rect', {}); return r.nativeCaret && r.nativeCaret.Y != null ? r.nativeCaret.Y : (r.pos && r.pos.Y) }
  const setup = async (view, track) => {
    assert.equal((await exec('load_document', { name: 'base.docx', bytes: Array.from(fs.readFileSync(basePath)) })).kind, 'writer')
    await ok('set_track_changes', { on: true })
    // a comment on P5, to check that comment anchors survive the view round-trip
    const m = (await ok('find_text_locations', { keyword: '未尽事宜' })).matches[0]
    await ok('add_comment', { anchor: m.anchorId, comment: 'db2209 anchor check' })
    await ok('set_revision_view', { mode: view })
    await read()
    await ok('debug_delete_mark_after', { index: J })
    await ok('set_track_changes', { on: track })
  }
  const comments = async () => (await ok('list_comments', {})).comments.map(c => c.content + '@' + c.anchorText).join('|')
  const check = (name, fn) => fn().then(() => console.log('  ok  ' + name), (e) => { failures++; console.log('  FAIL ' + name + ': ' + e.message.split('\n').slice(0, 6).join(' / ')) })

  for (const view of ['final', 'margin']) for (const track of [true, false]) for (const [tag, off, fwd, want] of ROWS) {
    await check(`${view} tracked=${track} ${tag}`, async () => {
      await setup(view, track)
      const c0 = await comments()
      await ok('debug_caret', { index: J, offset: off })
      const y0 = await caretY()
      await ok(fwd ? 'delete_forward' : 'delete_backward', {})
      const y1 = await caretY()
      const shown = await read()
      assert.equal(shown[J], want, 'visible text after the key')
      assert.equal(shown[J + 1], P5, 'next paragraph untouched')
      assert.equal(shown.length, FILL + 4, 'no paragraph added or lost')
      assert.ok(Math.abs(y1 - y0) < 40, `caret line jumped: ${y0} -> ${y1}`)
      assert.equal((await ok('set_revision_view', { mode: view })).requested, view)
      assert.equal(await comments(), c0, 'comment anchor survives')
      if (track) {
        await ok('set_revision_view', { mode: 'all' })
        const all = await read()
        assert.equal(all[J], P3, 'All Markup: P3 keeps its text (tracked)')
        assert.equal(all[J + 1], P4, 'All Markup: the mark deletion is still pending (two paragraphs)')
      }
    })
  }

  await check('final tracked: undo takes back exactly the inline-run deletion', async () => {
    await setup('final', true)
    await ok('debug_caret', { index: J, offset: 6 })
    await ok('delete_backward', {})
    assert.equal((await read())[J], '第三段：争提交仲裁' + P4)
    await ok('undo', {})
    assert.equal((await read())[J], P3 + P4, 'back to the joined original, mark deletion kept')
  })

  await check('final tracked: Backspace x3 in a row deletes exactly three characters', async () => {
    await setup('final', true)
    await ok('debug_caret', { index: J, offset: 6 })
    await Promise.all([ok('delete_backward', {}), ok('delete_backward', {}), ok('delete_backward', {})])
    assert.equal((await read())[J], '第三段提交仲裁' + P4)
  })

  await check('final tracked: Backspace x3 at an ordinary paragraph end runs where it is (no detour)', async () => {
    // Final view drops the end of a deletion that stops at the paragraph end; it must not pass for a hidden mark
    await setup('final', true)
    const P1 = '第一段：甲方应按期付款。'
    await ok('debug_caret', { index: J - 2, offset: P1.length })
    const d0 = (await ok('debug_detours')).n
    for (let k = 1; k <= 3; k++) { await ok('delete_backward', {}); assert.equal((await read())[J - 2], P1.slice(0, -k)) }
    assert.equal((await ok('debug_detours')).n - d0, 0, 'no detour')
    await ok('debug_caret', { index: J, offset: 6 })
    await ok('delete_backward', {})
    assert.equal((await ok('debug_detours')).n - d0, 1, 'the joined paragraph still detours')
  })

  // dev-board#2212 is an undo/redo-after-view-change bug: the detoured key's entry must redo in Final view too.
  const inlineStillTracked = async () => {
    await ok('set_revision_view', { mode: 'all' })
    const all = await read()
    assert.equal(all[J], P3, 'All Markup: P3 keeps its text (tracked)'); assert.equal(all[J + 1], P4, 'mark deletion still pending')
  }
  await check('final tracked: undo then redo puts the deletion back', async () => {
    await setup('final', true)
    await ok('debug_caret', { index: J, offset: 6 })
    await ok('delete_backward', {})
    await ok('undo', {})
    assert.equal((await read())[J], P3 + P4, 'undone')
    await ok('redo', {})
    assert.equal((await read())[J], '第三段：争提交仲裁' + P4, 'redone in Final view')
    await inlineStillTracked()
  })

  await check('final tracked: Backspace x3, undo x3, redo x3 step by step', async () => {
    await setup('final', true)
    await ok('debug_caret', { index: J, offset: 6 })
    const steps = ['第三段：争提交仲裁', '第三段：提交仲裁', '第三段提交仲裁']
    for (const want of steps) { await ok('delete_backward', {}); assert.equal((await read())[J], want + P4, 'key') }
    for (const want of [steps[1], steps[0], P3]) { await ok('undo', {}); assert.equal((await read())[J], want + P4, 'undo') }
    for (const want of steps) { await ok('redo', {}); assert.equal((await read())[J], want + P4, 'redo') }
    await inlineStillTracked()
  })

  if (process.env.SHOT_DIR) {
    await setup('final', true)
    await ok('debug_caret', { index: J, offset: 6 })
    await page.screenshot({ path: path.join(process.env.SHOT_DIR, 'final-before.png') })
    await ok('delete_backward', {})
    await page.screenshot({ path: path.join(process.env.SHOT_DIR, 'final-after.png') })
  }
} finally { await browser.close(); server.close() }
if (failures) { console.error(failures + ' failed'); process.exit(1) }
console.log('final-view-joined-delete: all passed')
