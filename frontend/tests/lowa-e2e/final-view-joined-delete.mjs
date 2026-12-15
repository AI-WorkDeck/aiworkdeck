#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2209, real engine: in Final view with changes tracked, Backspace/Delete in a paragraph that ends in a
// tracked-deleted (hidden) paragraph mark used to do nothing. Since dev-board#2237 Final hides the changes in the layout
// only, so the engine takes the key itself, with no detour through the inline view. Every key here goes through the worker's own delete_backward/delete_forward, like the editor's keyboard.
// Asserts, per key: exactly the expected visible character is gone, the mark deletion is still pending (All Markup
// shows the two paragraphs), the view is back where it was, the caret line did not jump, and the comment survives.
// Margin view must stay untouched: an earlier caret-based version deleted two characters there.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import { isDeepStrictEqual } from 'node:util'
import os from 'node:os'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const FILL = 80   // paragraphs before the case, so the caret sits far down a scrolled page
const P3 = '第三段：争议提交仲裁', P4 = '第四段：本合同自签署之日起生效。', P5 = '第五段：未尽事宜另行协商。'
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-final-view-joined-delete-'))
const basePath = path.join(dir, 'base.docx'), reviewerPath = path.join(dir, 'reviewer.docx'), mixedPath = path.join(dir, 'mixed.docx')
const longPath = path.join(dir, 'long.docx'), LONG_FILL = 240   // past the Margin scan cap (MARGIN_SCAN_PARAS = 200)
const hiddenPath = path.join(dir, 'hidden.docx')   // db#2244: another reviewer's deletion inside P4, no deleted mark
for (const out of [basePath, reviewerPath, mixedPath, longPath, hiddenPath]) execFileSync('python3', ['-I', '-c', `
import zipfile, sys
from xml.sax.saxutils import escape
paras = ['F%d：填充段落，用来把案例推到页面下方。' % i for i in range(${LONG_FILL} if len(sys.argv) > 2 and sys.argv[2] == 'long' else ${FILL})] + ['第一段：甲方应按期付款。', '第二段：乙方应按期交货。', '${P3}', '${P4}', '${P5}']
mark = '<w:pPr><w:rPr><w:del w:id="901" w:author="QA Reviewer" w:date="2026-12-10T10:00:00Z"/></w:rPr></w:pPr>'
run = lambda t: '<w:r><w:t xml:space="preserve">' + escape(t) + '</w:t></w:r>'
def para(p):
  if len(sys.argv) > 2 and sys.argv[2] == 'mixed' and p == '${P3}':   # another reviewer's insertion inside P3
    return '<w:p>' + mark + run('第三段：') + '<w:ins w:id="902" w:author="QA Reviewer" w:date="2026-12-10T10:00:00Z">' + run('争议') + '</w:ins>' + run('提交仲裁') + '</w:p>'
  if len(sys.argv) > 2 and sys.argv[2] in ('mixed', 'hidden') and p == '${P4}':   # a third reviewer's deletion inside P4
    return '<w:p>' + run('第四段：') + '<w:del w:id="903" w:author="Other Reviewer" w:date="2026-12-10T10:00:00Z"><w:r><w:delText>旧文</w:delText></w:r></w:del>' + run('本合同自签署之日起生效。') + '</w:p>'
  return '<w:p>' + (mark if len(sys.argv) > 2 and sys.argv[2] != 'hidden' and p == '${P3}' else '') + run(p) + '</w:p>'
body = ''.join(para(p) for p in paras)
doc = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + body + '</w:body></w:document>'
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, out, ...(out === reviewerPath ? ['reviewer'] : out === mixedPath ? ['mixed'] : out === longPath ? ['long'] : out === hiddenPath ? ['hidden'] : [])])

// Test-only worker actions: delete one paragraph's mark alone as a tracked change, and park the caret at a model
// paragraph/offset (paragraph numbers count model paragraphs of the current view).
// Final keeps the deletions in the model and hides them in the layout (dev-board#2237): positions here count the text
// the view shows, so they are looked up with the deletions out of the model, like the worker's own final-text reads.
const SHOWN = String.raw`function shownPositions(fn) {
  if (typeof layoutHidesChanges !== 'function' || !layoutHidesChanges()) return fn();
  withViewOnlyChange(function () { applyRevisionView('final'); });
  try { return fn(); } finally { withViewOnlyChange(function () { applyRevisionView('all'); }); }
}
`
const DEBUG = String.raw`
  debug_delete_mark_after(p) {
    return shownPositions(function () {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    xModel.setPropertyValue('RecordChanges', true);
    const c = text.createTextCursorByRange(para.getEnd()); c.goRight(1, true); c.setString('');
    return { success: true };
    });
  },
  debug_caret(p) {
    return shownPositions(function () {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    const c = text.createTextCursorByRange(para.getStart()); if (p.offset) c.goRight(p.offset, false);
    ctrl.getViewCursor().gotoRange(c, false);
    return { success: true };
    });
  },
  debug_select2(p) {
    return shownPositions(function () {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0; const at = {};
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.a) at.a = el; if (k === p.b) at.b = el; k++; } }
    const a = text.createTextCursorByRange(at.a.getStart()); a.goRight(p.ao, false);
    const b = text.createTextCursorByRange(at.b.getStart()); b.goRight(p.bo, false);
    const vc = ctrl.getViewCursor(); vc.gotoRange(a, false); vc.gotoRange(b, true);
    return { success: true, selected: String(vc.getString()) };
    });
  },
  debug_undo_title() { const um = xModel.getUndoManager(); return { success: true, title: um.isUndoPossible() ? String(um.getCurrentUndoActionTitle()) : '' }; },
  debug_view() { return { success: true, sc: readShowChanges(), m: readShowChangesInMargin() }; },
  debug_mark_sel() { const vc = ctrl.getViewCursor(); self.__sSel = { s: vc.getStart(), e: vc.getEnd() }; return { success: true }; },
  debug_caret_side() {
    return shownPositions(function () {
    const t = xModel.getText(), vc = ctrl.getViewCursor(), c = vc.getStart(), S = self.__sSel;
    return { success: true, side: t.compareRegionStarts(c, S.s) === 0 ? 'start' : t.compareRegionStarts(c, S.e) === 0 ? 'end' : 'other', collapsed: vc.isCollapsed() };
    });
  },
  debug_detours() { return { success: true, n: self.__detours || 0 }; },
  debug_select(p) {
    return shownPositions(function () {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    const c = text.createTextCursorByRange(para.getStart()); c.goRight(p.from, false); c.goRight(p.to - p.from, true);
    const vc = ctrl.getViewCursor(); vc.gotoRange(c.getStart(), false); vc.gotoRange(c.getEnd(), true);
    return { success: true, selected: String(vc.getString()) };
    });
  },
`
const NAMES = ['debug_delete_mark_after', 'debug_caret', 'debug_detours', 'debug_select', 'debug_view', 'debug_select2', 'debug_undo_title', 'debug_mark_sel', 'debug_caret_side']
// The saved .docx, paragraphs J..J+2: the paragraph-mark deletion's author and each run as [kind, author, text].
function savedParas(bytes, from = FILL + 2, to = FILL + 5) {
  const f = path.join(dir, 'saved.docx')
  fs.writeFileSync(f, Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)))
  return JSON.parse(execFileSync('python3', ['-I', '-c', `
import zipfile, re, sys, json
d = zipfile.ZipFile(sys.argv[1]).read('word/document.xml').decode()
out = []
for p in re.findall(r'<w:p[ >].*?</w:p>', d, re.S)[int(sys.argv[2]):int(sys.argv[3])]:
  ppr = re.search(r'<w:pPr>.*?</w:pPr>', p, re.S)
  m = re.search(r'<w:del [^>]*w:author="([^"]*)"', ppr.group(0)) if ppr else None
  runs = []
  for r in re.finditer(r'<w:del [^>]*w:author="([^"]*)"[^>/]*>(.*?)</w:del>|<w:ins [^>]*w:author="([^"]*)"[^>/]*>(.*?)</w:ins>|<w:r[ >].*?</w:r>', re.sub(r'<w:pPr>.*?</w:pPr>', '', p, flags=re.S), re.S):
    if r.group(1) is not None: runs.append(['del', r.group(1), ''.join(re.findall(r'<w:delText[^>]*>([^<]*)', r.group(2)))])
    elif r.group(3) is not None: runs.append(['ins', r.group(3), ''.join(re.findall(r'<w:t[^>]*>([^<]*)', r.group(4)))])
    else: runs.append(['live', '', ''.join(re.findall(r'<w:t[^>]*>([^<]*)', r.group(0)))])
  out.append({'mark': m.group(1) if m else None, 'runs': runs})
print(json.dumps(out, ensure_ascii=False))
`, f, String(from), String(to)]).toString())
}
const textOf = (para, kind, notAuthor) => para.runs.filter(r => r[0] === kind && r[1] !== notAuthor).map(r => r[2]).join('')
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    if (!s.includes('const EXEC = {')) throw new Error('office_thread.js: anchor missing')
    if (!/function deleteInline\(target, fn(, title)?\) \{/.test(s)) throw new Error('office_thread.js: deleteInline missing')
    return Buffer.from(s.replace('const EXEC = {', SHOWN + 'const EXEC = {\n' + DEBUG)
      .replace(/function deleteInline\(target, fn(, title)?\) \{/, (m) => m + '\n  self.__detours = (self.__detours || 0) + 1;'), 'utf8')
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
  let page = await openEditor(browser)   // let: the known-hang rows at the end each get a fresh editor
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
    assert.equal((await ok('debug_detours')).n - d0, 0, 'nor in the joined paragraph: the mark is in the model (dev-board#2237)')
  })

  const inlineStillTracked = async () => {
    await ok('set_revision_view', { mode: 'all' })
    const all = await read()
    assert.equal(all[J], P3, 'All Markup: P3 keeps its text (tracked)'); assert.equal(all[J + 1], P4, 'mark deletion still pending')
  }
  // QA R5 (db#2209 retest): a selection across or before the hidden mark; only the part after the mark was struck
  const SELECTS = [
    ['R5 across the mark (仲裁第四)', 8, 12, '第三段：争议提交' + P4.slice(2), 0],
    ['before the mark (争议)', 4, 6, '第三段：提交仲裁' + P4, 0],
    ['after the mark (本合同)', 14, 17, P3 + '第四段：自签署之日起生效。', 0],
  ]
  for (const [tag, from, to, want, detours] of SELECTS) for (const fwd of [false, true]) {
    await check(`final tracked: selection ${tag} + ${fwd ? 'Delete' : 'Backspace'}`, async () => {
      await setup('final', true)
      const sel = await ok('debug_select', { index: J, from, to })
      const y0 = await caretY(), d0 = (await ok('debug_detours')).n
      await ok(fwd ? 'delete_forward' : 'delete_backward', {})
      const shown = await read()
      assert.equal(shown[J], want, 'visible text after the key (selected ' + JSON.stringify(sel.selected) + ')')
      assert.equal(shown[J + 1], P5, 'next paragraph untouched')
      assert.equal((await ok('debug_detours')).n - d0, detours, 'detours')
      assert.ok(Math.abs((await caretY()) - y0) < 40, 'caret stays on the line')
      await ok('undo', {})
      assert.equal((await read())[J], P3 + P4, 'one undo takes the whole selection deletion back')
      await ok('redo', {})
      assert.equal((await read())[J], want, 'redo')
      await inlineStillTracked()
    })
  }

  // dev-board#2234 (QA R5 in Margin view, P1): with another reviewer's paragraph-mark deletion pending, a selection
  // across the hidden mark + Backspace silently ACCEPTED that deletion (P3+P4 saved as one paragraph) and, after
  // earlier keys, dropped their tracked deletions and filed P4's live text under the reviewer. Every selection edit
  // (keys, typing over, paste/replace, the tool's delete) must keep the mark deletion and the earlier deletions in the
  // saved file, in every hidden-redline view, and leave the user's view as it was.
  const REVIEWER = 'QA Reviewer'
  const setupReviewer = async (view) => {
    assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(reviewerPath)) })).kind, 'writer')
    await ok('set_track_changes', { on: true })
    await ok('set_revision_view', { mode: view })
    assert.equal((await read())[J], P3 + P4, 'the reviewer fixture shows P3+P4 joined')
    return ok('debug_view')
  }
  const saved = async () => savedParas((await ok('export_document', { name: 'saved.docx' })).bytes)
  const markKept = (sv) => {
    assert.equal(sv[0].mark, REVIEWER, 'saved: the reviewer\'s paragraph-mark deletion is still pending (P3 is its own w:p)')
    for (const para of sv) assert.equal(textOf(para, 'del', '') .length, textOf(para, 'del', REVIEWER).length, 'saved: no text filed as deleted by the reviewer')
    assert.equal(textOf(sv[2], 'live'), P5, 'saved: P5 untouched')
  }
  const TITLES = { Backspace: '删除', Delete: '删除', 'type over': '输入', 'paste/replace': '替换', 'tool delete_selection': '删除' }
  const OPS = {
    Backspace: (x) => x('delete_backward', {}),
    Delete: (x) => x('delete_forward', {}),
    'type over': (x) => x('insert_at_cursor', { text: 'X', replaceSelection: true }),
    'paste/replace': (x) => x('replace_selection', { text: 'X' }),
    'tool delete_selection': (x) => x('delete_selection', {}),
  }
  for (const view of ['margin', 'balloons', 'final']) for (const [opName, op] of Object.entries(OPS)) {
    await check(`${view} tracked, reviewer's mark: selection 仲裁第四 + ${opName} keeps the mark deletion in the file`, async () => {
      const v0 = await setupReviewer(view)
      assert.equal((await ok('debug_select', { index: J, from: 8, to: 12 })).selected, '仲裁第四')
      await op(ok)
      const typed = /type|paste/.test(opName) ? 'X' : ''
      assert.equal((await read())[J], '第三段：争议提交' + typed + P4.slice(2), 'visible text after the edit')
      // Final edits natively, as All Markup does: the engine names the entry itself (dev-board#2237)
      if (view !== 'final') assert.equal((await ok('debug_undo_title')).title, TITLES[opName], 'the undo entry is labelled for the operation')
      const v1 = await ok('debug_view')
      assert.deepEqual([v1.sc, v1.m], [v0.sc, v0.m], 'the view the user was in comes back')
      const sv = await saved()
      markKept(sv)
      assert.equal(textOf(sv[0], 'live'), '第三段：争议提交', 'saved P3 live text'); assert.equal(textOf(sv[0], 'del', REVIEWER), '仲裁', 'saved P3: 仲裁 tracked')
      assert.equal(textOf(sv[1], 'del', REVIEWER), '第四', 'saved P4: 第四 tracked')
      assert.equal(sv[1].runs.filter(r => r[0] !== 'del').map(r => r[2]).join(''), typed + P4.slice(2), 'saved P4 live text')
      await ok('undo', {})
      assert.equal((await read())[J], P3 + P4, 'one undo takes the whole edit back')
      const su = await saved()
      assert.equal(su[0].mark, REVIEWER, 'after undo: mark deletion still pending')
      assert.equal(textOf(su[0], 'del', REVIEWER) + textOf(su[1], 'del', REVIEWER), '', 'after undo: no tracked deletion left')
      await ok('redo', {})
      assert.equal((await read())[J], '第三段：争议提交' + typed + P4.slice(2), 'redo puts the edit back')
      markKept(await saved())
    })
  }
  // Q (db#2234, packaged baseline): after case (b), Cmd+Z replayed at a shifted position and split the paragraph above
  // (F39 in Q's file), Cmd+Shift+Z then truncated it. Undo x3 must give back the whole original file, redo x3 the edited
  // one, paragraph by paragraph (every paragraph, every run, every author).
  const savedAll = async () => savedParas((await ok('export_document', { name: 'saved.docx' })).bytes, 0, 100000)
  for (const view of ['margin', 'balloons']) {
    await check(`${view} tracked, reviewer's mark: Q's (b) then undo x3 / redo x3 restore the whole file exactly`, async () => {
      await setupReviewer(view)
      const orig = await savedAll()
      await ok('debug_caret', { index: J, offset: 10 }); await ok('delete_backward', {})
      await ok('debug_caret', { index: J, offset: 9 }); await ok('delete_forward', {})
      await ok('debug_select', { index: J, from: 7, to: 10 }); await ok('delete_backward', {})
      const edited = await savedAll()
      for (let k = 0; k < 3; k++) await ok('undo', {})
      assert.deepEqual(await savedAll(), orig, 'after undo x3 the file equals the original (no shifted replay, F79 intact)')
      assert.equal((await read())[J], P3 + P4)
      for (let k = 0; k < 3; k++) await ok('redo', {})
      assert.deepEqual(await savedAll(), edited, 'after redo x3 the file equals the edited one')
      assert.equal((await read())[J], '第三段：争议提段：本合同自签署之日起生效。')
    })
  }
  // an entry recorded where the user is, then a detoured one: both undo and redo in order, the whole file exact
  for (const view of ['final', 'margin', 'balloons']) {
    await check(`${view} tracked, reviewer's mark: Backspace in P1, then selection across + type over, undo x2 / redo x2 exact`, async () => {
      await setupReviewer(view)
      const orig = await savedAll()
      await ok('debug_caret', { index: J - 2, offset: 4 }); await ok('delete_backward', {})
      await ok('debug_select', { index: J, from: 8, to: 12 }); await ok('insert_at_cursor', { text: 'X', replaceSelection: true })
      const edited = await savedAll()
      await ok('undo', {}); await ok('undo', {})
      assert.deepEqual(await savedAll(), orig, 'after undo x2 the file equals the original')
      await ok('redo', {}); await ok('redo', {})
      assert.deepEqual(await savedAll(), edited, 'after redo x2 the file equals the edited one')
    })
  }
  for (const view of ['margin', 'balloons']) {
    await check(`${view} tracked, reviewer's mark: Backspace 裁, Delete 第, then selection across + Backspace keeps every deletion (Q's (b))`, async () => {
      await setupReviewer(view)
      await ok('debug_caret', { index: J, offset: 10 }); await ok('delete_backward', {})   // 裁
      await ok('debug_caret', { index: J, offset: 9 }); await ok('delete_forward', {})     // 第
      assert.equal((await read())[J], '第三段：争议提交仲四段：本合同自签署之日起生效。')
      assert.equal((await ok('debug_select', { index: J, from: 7, to: 10 })).selected, '交仲四')
      await ok('delete_backward', {})
      assert.equal((await read())[J], '第三段：争议提段：本合同自签署之日起生效。')
      const sv = await saved()
      markKept(sv)
      assert.equal(textOf(sv[0], 'del', REVIEWER), '交仲裁', 'saved P3: 裁 (earlier key) and 交仲 tracked')
      assert.equal(textOf(sv[1], 'del', REVIEWER), '第四', 'saved P4: 第 (earlier key) and 四 tracked')
      assert.equal(textOf(sv[1], 'live'), '段：本合同自签署之日起生效。', 'saved P4: the rest stays live')
    })
  }

  // E review (#2271): two detoured edits in a row leave two inline-recorded entries; undoing the lower one in a margin
  // view was the #587 hang. Both undo and both redo must go inline, the engine must stay alive, the file must match.
  for (const view of ['margin', 'balloons']) {
    await check(`${view} tracked, reviewer's mark: two detoured edits, undo x2, redo x2 (no hang, file back)`, async () => {
      await setupReviewer(view)
      await ok('debug_select', { index: J, from: 8, to: 12 }); await ok('delete_backward', {})
      const one = '第三段：争议提交' + P4.slice(2)
      assert.equal((await read())[J], one)
      await ok('debug_select', { index: J, from: 7, to: 9 }); await ok('insert_at_cursor', { text: 'Y', replaceSelection: true })
      const two = '第三段：争议提Y' + P4.slice(3)
      assert.equal((await read())[J], two)
      await ok('undo', {}); assert.equal((await read())[J], one, 'undo 1')
      await ok('undo', {}); assert.equal((await read())[J], P3 + P4, 'undo 2')
      const su = await saved()
      assert.equal(su[0].mark, REVIEWER); assert.equal(textOf(su[0], 'del', REVIEWER) + textOf(su[1], 'del', REVIEWER), '', 'file back to the original')
      await ok('redo', {}); assert.equal((await read())[J], one, 'redo 1')
      await ok('redo', {}); assert.equal((await read())[J], two, 'redo 2')
      const sr = await saved()
      markKept(sr)
      assert.equal(textOf(sr[0], 'del', REVIEWER), '交仲裁', 'saved P3 after redo'); assert.equal(textOf(sr[1], 'del', REVIEWER), '第四段', 'saved P4 after redo')
      const v = await ok('debug_view'); assert.equal(v.m, true, 'still in the margin view')
    })
  }
  // E review: a selection that starts exactly at the hidden mark (Shift+Right from the join) or ends exactly at it
  const EDGES = [
    ['starting at the mark (第四)', 10, 12, '第三段：争议提交仲裁' + P4.slice(2), '', '第四'],
    ['ending at the mark (仲裁)', 8, 10, '第三段：争议提交' + P4, '仲裁', ''],
  ]
  for (const view of ['margin', 'balloons', 'final']) for (const [tag, from, to, want, d3, d4] of EDGES) for (const opName of ['Backspace', 'type over']) {
    await check(`${view} tracked, reviewer's mark: selection ${tag} + ${opName} keeps the mark deletion`, async () => {
      await setupReviewer(view)
      await ok('debug_select', { index: J, from, to })
      await OPS[opName](ok)
      const typed = opName === 'type over' ? 'X' : ''
      const shown = (await read())[J]
      assert.equal(shown, want.slice(0, from === 10 ? 10 : 8) + typed + want.slice(from === 10 ? 10 : 8), 'visible text')
      const sv = await saved()
      markKept(sv)
      assert.equal(textOf(sv[0], 'del', REVIEWER), d3, 'saved P3 deletions'); assert.equal(textOf(sv[1], 'del', REVIEWER), d4, 'saved P4 deletions')
    })
  }

  for (const view of ['margin', 'final']) {
    await check(`${view} tracked, reviewer's mark: selection from P2 across the hidden mark + Backspace keeps the mark deletion`, async () => {
      await setupReviewer(view)
      const sel = await ok('debug_select2', { a: J - 1, ao: 4, b: J, bo: 12 })
      assert.ok(sel.selected.endsWith('仲裁第四'), 'selected ' + JSON.stringify(sel.selected))
      await ok('delete_backward', {})
      const sv = await saved()
      markKept(sv)
      assert.equal(textOf(sv[0], 'del', REVIEWER), P3, 'saved P3: all of it tracked')
      assert.equal(textOf(sv[1], 'del', REVIEWER), '第四', 'saved P4: 第四 tracked')
      assert.equal(textOf(sv[1], 'live'), P4.slice(2), 'saved P4: the rest stays live')
    })
  }

  // dev-board#2212 is an undo/redo-after-view-change bug: the detoured key's entry must redo in Final view too.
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

  // Multi-paragraph selections, undo/redo whole-file exact (lead, db#2234 round 2). Clean doc: live marks only, every
  // view, no detour. Reviewer doc: 28 paragraphs ending inside P4, crossing 27 live marks and the reviewer's hidden one
  // (under the scan cap: Margin/balloons delete the pieces in place, Final detours inline).
  const loadBase = async (view) => {
    assert.equal((await exec('load_document', { name: 'base.docx', bytes: Array.from(fs.readFileSync(basePath)) })).kind, 'writer')
    await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view }); await read()
  }
  const roundTrip = async (op) => {
    const orig = await savedAll()
    if (op === 'type over') await ok('insert_at_cursor', { text: 'X', replaceSelection: true }); else await ok('delete_backward', {})
    const edited = await savedAll()
    assert.notDeepEqual(edited, orig, 'the edit changed the file')
    await ok('undo', {})
    assert.deepEqual(await savedAll(), orig, 'undo gives back the whole original file')
    await ok('redo', {})
    assert.deepEqual(await savedAll(), edited, 'redo gives back the whole edited file')
  }
  // Known engine hang, the same on master (dev-board#2237): in Margin/balloons, redo of a type-over on a multi-paragraph
  // selection never returns. Those rows run last, each in a fresh editor, as strict XFAILs: an unexpected pass fails
  // the run, so the fix of #2237 shows up here.
  const knownHang = (view, op) => (view === 'margin' || view === 'balloons') && op === 'type over'
  const MULTI = []
  for (const view of ['all', 'final', 'margin', 'balloons']) for (const op of ['Backspace', 'type over']) {
    MULTI.push([view, op, `${view} tracked, clean doc: 30-paragraph selection + ${op}, undo/redo whole file exact`, async () => {
      await loadBase(view)
      await ok('debug_select2', { a: 10, ao: 3, b: 39, bo: 3 })
      await roundTrip(op)
    }])
  }
  for (const view of ['final', 'margin', 'balloons']) for (const op of ['Backspace', 'type over']) {
    MULTI.push([view, op, `${view} tracked, reviewer's mark: 28-paragraph selection across it + ${op}, undo/redo whole file exact`, async () => {
      await setupReviewer(view)
      await ok('debug_select2', { a: J - 27, ao: 2, b: J, bo: P3.length + 4 })
      await roundTrip(op)
      assert.equal((await read())[J - 27].slice(0, 2), 'F5', 'the selection start paragraph survives in view')
    }])
  }
  for (const [view, op, name, fn] of MULTI) if (!knownHang(view, op)) await check(name, fn)
  // E, round 2: in Margin/balloons a long selection WITHOUT a hidden mark stays a native edit (no scan cap there), so
  // no inline-recorded entry lands among margin ones. 46 paragraphs before the reviewer's mark, then a plain edit.
  for (const view of ['margin', 'balloons']) for (const op of ['Backspace', 'type over']) {
    await check(`${view} tracked, reviewer's mark later on: 46-paragraph selection without it + ${op}, then a plain edit: native, undo exact; Backspace redo exact or the known db#2237 hang`, async () => {
      await setupReviewer(view)
      const orig = await savedAll(), d0 = (await ok('debug_detours')).n
      await ok('debug_select2', { a: 0, ao: 2, b: 45, bo: 2 })
      if (op === 'type over') await ok('insert_at_cursor', { text: 'X', replaceSelection: true }); else await ok('delete_backward', {})
      assert.equal((await ok('debug_detours')).n - d0, 0, 'no detour: the engine edits natively')
      const first = await savedAll()
      const p5 = (await read()).findIndex((t) => t.startsWith('第五段'))
      await ok('debug_caret', { index: p5, offset: 2 }); await ok('insert_at_cursor', { text: 'Y' })
      const second = await savedAll()
      await ok('undo', {}); assert.deepEqual(await savedAll(), first, 'undo 1: the plain edit')
      await ok('undo', {}); assert.deepEqual(await savedAll(), orig, 'undo 2: the whole original file')
      if (op === 'type over') return   // redo of a multi-paragraph type-over hangs in margin views on master too (db#2237)
      // Known (db#2237): redo of this native Backspace fails in Margin/balloons: it hangs (always in a fresh editor, on
      // master too), or, after other rows, the engine's redo throws ('nothing to redo', seen in CI) or it returns. Only
      // those two failures are tolerated: a redo that returns must be exact.
      const hangs = async (step) => {
        const failed = await ok('redo', {}).then(() => false, (e) => { if (/^redo .*(EDITOR_RESULT_TIMEOUT|"nothing to redo")/.test(e.message)) return true; throw e })
        if (failed) {
          console.log(`  XFAIL-step ${view} 46-paragraph Backspace: ${step} fails (known, db#2237, same on master)`)
          await page.close(); page = await openEditor(browser)   // a hang leaves that editor dead
        }
        return failed
      }
      if (await hangs('redo 1')) return
      assert.deepEqual(await savedAll(), first, 'redo 1')
      if (await hangs('redo 2')) return
      assert.deepEqual(await savedAll(), second, 'redo 2')
    })
  }
  // E, round 3: past MARGIN_SCAN_PARAS a selection is not scanned and takes the inline detour, mark or not. A plain
  // margin edit after it must not shift either undo. 230 paragraphs without the reviewer's mark (it is at LONG_FILL + 2).
  for (const view of ['margin', 'balloons']) for (const op of ['Backspace', 'type over']) {
    await check(`${view} tracked, ${LONG_FILL + 5}-paragraph doc: 230-paragraph selection without the mark + ${op} (over the scan cap: inline detour), then a plain edit: undo/redo exact`, async () => {
      const readLong = async () => (await ok('get_document_text', { startParagraph: 0, maxParagraphs: 400 })).paragraphs.map(p => p.text)
      assert.equal((await exec('load_document', { name: 'long.docx', bytes: Array.from(fs.readFileSync(longPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      assert.equal((await readLong())[LONG_FILL + 2], P3 + P4, 'the long fixture shows P3+P4 joined')
      const orig = await savedAll(), d0 = (await ok('debug_detours')).n
      await ok('debug_select2', { a: 0, ao: 2, b: 229, bo: 2 })
      if (op === 'type over') await ok('insert_at_cursor', { text: 'X', replaceSelection: true }); else await ok('delete_backward', {})
      assert.equal((await ok('debug_detours')).n - d0, 1, 'over the cap: one inline detour')
      const first = await savedAll()
      const p5 = (await readLong()).findIndex((t) => t.startsWith('第五段'))
      await ok('debug_caret', { index: p5, offset: 2 }); await ok('insert_at_cursor', { text: 'Y' })
      const second = await savedAll()
      await ok('undo', {}); assert.deepEqual(await savedAll(), first, 'undo 1: the plain edit')
      await ok('undo', {}); assert.deepEqual(await savedAll(), orig, 'undo 2: the whole original file')
      if (op === 'type over') return   // redo of a multi-paragraph type-over hangs in margin views on master too (db#2237)
      await ok('redo', {}); assert.deepEqual(await savedAll(), first, 'redo 1')
      await ok('redo', {}); assert.deepEqual(await savedAll(), second, 'redo 2')
    })
  }
  // caret after a selection delete across the mark: where the engine natively leaves it in these views (selection
  // start, for Backspace and Delete alike; measured on master with a clean doc)
  for (const view of ['final', 'margin', 'balloons']) for (const op of ['delete_backward', 'delete_forward']) {
    await check(`${view} tracked, reviewer's mark: ${op} on a selection across it leaves the caret at the selection start, like a native delete`, async () => {
      await setupReviewer(view)
      await ok('debug_select2', { a: J, ao: 7, b: J, bo: 13 }); await ok('debug_mark_sel', {})
      await ok(op, {})
      assert.deepEqual(await ok('debug_caret_side', {}), { success: true, side: 'start', collapsed: true })
    })
  }

  if (process.env.SHOT_DIR) {
    await setup('final', true)
    await ok('debug_caret', { index: J, offset: 6 })
    await page.screenshot({ path: path.join(process.env.SHOT_DIR, 'final-before.png') })
    await ok('delete_backward', {})
    await page.screenshot({ path: path.join(process.env.SHOT_DIR, 'final-after.png') })
  }
  // Lead (dev-board#2234 round 3): real documents hold other reviewers' changes. A selection across the reviewer's
  // hidden mark that also holds another reviewer's insertion (争议, P3) and a third reviewer's hidden deletion (旧文, P4):
  // the edit succeeds, the typed text is there, the mark and every other redline keep their author, only the selected
  // text is struck by the user, and undo/redo give back the whole file.
  const MIXED_OPS = {
    Backspace: (x) => x('delete_backward', {}),
    Delete: (x) => x('delete_forward', {}),
    Cut: (x) => x('delete_backward', { clipboard: true }),
    'type over': (x) => x('insert_at_cursor', { text: 'X', replaceSelection: true }),
    paste: (x) => x('replace_selection', { text: 'X', clipboard: true }),
    'AI replace': (x) => x('replace_selection', { text: 'X' }),
  }
  const REVIEWERS = ['QA Reviewer', 'Other Reviewer']
  const runsOf = (para, kind, who) => para.runs.filter(r => r[0] === kind && (who ? r[1] === who : !REVIEWERS.includes(r[1]))).map(r => r[2]).join('')
  for (const view of ['margin', 'balloons']) for (const [opName, op] of Object.entries(MIXED_OPS)) {
    await check(`${view} tracked, reviewer's mark + other reviewers' redlines inside the selection: ${opName} keeps them all (undo: strict XFAIL db#2237)`, async () => {
      assert.equal((await exec('load_document', { name: 'mixed.docx', bytes: Array.from(fs.readFileSync(mixedPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      assert.equal((await read())[J], P3 + P4, 'the fixture shows P3+P4 joined, 旧文 hidden')
      const orig = await savedAll()
      assert.equal((await ok('debug_select', { index: J, from: 2, to: 16 })).selected, '段：争议提交仲裁第四段：本合')
      await op(ok)
      const typed = /type|paste|replace/.test(opName) ? 'X' : ''
      // 争议 stays shown: the user's deletion stacks on the reviewer's insertion (saved as a deleted insertion), as on master
      assert.equal((await read())[J], '第三争议' + typed + '同自签署之日起生效。', 'visible text after the edit')
      const [p3, p4] = await saved()
      assert.equal(p3.mark, 'QA Reviewer', 'the mark deletion is still pending, by the reviewer')
      assert.equal(runsOf(p3, 'del'), '段：提交仲裁', 'P3: only the selected live text is struck, by the user')
      assert.equal(runsOf(p4, 'del'), '第四段：本合', 'P4: only the selected live text is struck, by the user')
      assert.ok(p3.runs.some(r => r[0] === 'ins' && r[1] === 'QA Reviewer'), "the reviewer's insertion keeps its author")
      assert.equal(runsOf(p4, 'del', 'Other Reviewer'), '旧文', "the third reviewer's deletion is intact (db#2244)")
      assert.equal(runsOf(p3, 'del', 'QA Reviewer') + runsOf(p4, 'del', 'QA Reviewer'), '', 'nothing filed under the reviewer')
      assert.ok(p4.runs.some(r => r[2].includes('同自签署之日起生效。') && r[0] !== 'del'), 'the rest of P4 is live')
      if (typed) assert.ok([p3, p4].some(p => p.runs.some(r => r[0] !== 'del' && r[2].includes(typed))), 'the typed text is in the file')
      // Strict XFAIL (db#2237, pre-existing, master worse): with other reviewers' redlines inside the selection, Margin
      // undo replays them paragraphs away from where they were. A whole-file exact undo here means #2237 is fixed.
      await ok('undo', {})
      if (isDeepStrictEqual(await savedAll(), orig)) throw new Error('XPASS: undo is exact now (db#2237 fixed?): assert undo/redo again')
      console.log(`  XFAIL-step ${view} ${opName}: undo not exact (known, db#2237, master worse)`)
      // redo is not checked: after an inexact undo there is no exact file to redo to (restore with the undo assert)
    })
  }
  // db#2244: another reviewer's tracked deletion inside the selection, no deleted mark anywhere. In Margin/balloons it is
  // hidden (a zero-width point) and the engine used to drop it from the file on any delete/type-over across it. Every
  // view keeps it now; the user's deletion is split around it, one undo entry, undo/redo whole-file exact.
  for (const view of ['all', 'final', 'margin', 'balloons']) for (const [opName, op] of Object.entries(MIXED_OPS)) {
    await check(`${view} tracked, another reviewer's hidden deletion inside the selection: ${opName} keeps it, undo/redo exact (db#2244)`, async () => {
      assert.equal((await exec('load_document', { name: 'hidden.docx', bytes: Array.from(fs.readFileSync(hiddenPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      const P4i = J + 1, inline = view === 'all'
      assert.equal((await read())[P4i], inline ? '第四段：旧文本合同自签署之日起生效。' : P4, 'the fixture shows 旧文 only inline')
      const orig = await savedAll()
      assert.equal((await ok('debug_select', { index: P4i, from: 2, to: inline ? 8 : 6 })).selected, inline ? '段：旧文本合' : '段：本合')
      await op(ok)
      const typed = /type|paste|replace/.test(opName) ? 'X' : ''
      const [, p4] = await saved()
      assert.equal(runsOf(p4, 'del', 'Other Reviewer'), '旧文', "saved: the other reviewer's deletion is still there, by them")
      assert.equal(runsOf(p4, 'del'), '段：本合', 'saved: only the selected live text is struck, by the user')
      assert.ok(p4.runs.some(r => r[0] === 'live' && r[2].includes('第四')) && p4.runs.some(r => r[0] === 'live' && r[2].includes('同自签署之日起生效。')), 'saved: the rest of P4 is live')
      if (typed) assert.ok(p4.runs.some(r => r[0] === 'ins' && r[2].includes(typed)), 'saved: the typed text is a tracked insertion')
      const edited = await savedAll()
      // Known, pre-existing (same on master; Q, db#2234 round 2): in Inline markup and Final a replace (paste, AI replace)
      // is two undo steps there (the insert, then the deletion). Margin/balloons pieces are one.
      const steps = (view === 'all' || view === 'final') && /paste|replace/.test(opName) ? 2 : 1
      await ok('undo', { steps }); assert.deepEqual(await savedAll(), orig, `undo x${steps} gives back the whole original file`)
      await ok('redo', { steps }); assert.deepEqual(await savedAll(), edited, `redo x${steps} gives back the whole edited file`)
    })
  }
  // last: a known hang leaves that editor dead
  for (const [view, op, name, fn] of MULTI) {
    if (!knownHang(view, op)) continue
    await page.close(); page = await openEditor(browser)
    await fn().then(
      () => { failures++; console.log(`  XPASS ${name}  (db#2237 fixed? make this row a normal check)`) },
      (e) => {
        // only the known failure counts as expected: redo never returning, or the engine reporting nothing to redo
        // (the same db#2237 failure; which one shows varies by machine, E review of #2293)
        if (/^redo .*(EDITOR_RESULT_TIMEOUT|nothing to redo)/.test(e.message)) console.log(`  XFAIL ${name}  (known, db#2237, redo hangs or nothing to redo, same on master)`)
        else { failures++; console.log(`  FAIL ${name}: ${e.message.split('\n').slice(0, 6).join(' / ')}`) }
      })
  }
} finally { await browser.close(); server.close() }
if (failures) { console.error(failures + ' failed'); process.exit(1) }
console.log('final-view-joined-delete: all passed')
