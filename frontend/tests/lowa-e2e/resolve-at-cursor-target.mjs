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
// Review of #2288: a caret that only touches a change (P4 offset 0 or the end of P3 next to the mark deletion, the
// join point in Margin view, a zero-width deletion) is not "at the cursor" either; press 1 returns the selected
// change's identifier and press 2 resolves only that one (the toolbar sends it back as expectedIdentifier). Final view
// refuses a deletion it hides (HIDDEN_IN_FINAL_VIEW).
// Round 3 (review r2): a strict hit always wins over press 1's change; press 2 confirms only while the caret, undo top and
// document are unchanged (a caller without the identifier confirms with the same second call); the user's own change
// alone at the caret resolves in one press.
// Rows: the caret on plain text before the mark: Reject and Accept change nothing. Accept at the caret, then press
// again without moving: press 1 changes nothing in the file, press 2 resolves exactly the reviewer's mark. Boundary
// carets. A word deleted by one reviewer touching another reviewer's insertion (Margin/Balloons).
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

// Second fixture: in W1 one reviewer deleted 应当 and another inserted 须 right there (touching changes).
const OTHER = 'Other Reviewer'
const wordPath = path.join(dir, 'word.docx')
execFileSync('python3', ['-I', '-c', `
import zipfile, sys
run = lambda t: '<w:r><w:t xml:space="preserve">' + t + '</w:t></w:r>'
w1 = '<w:p>' + run('W1：甲方') + '<w:del w:id="911" w:author="${OTHER}" w:date="2026-12-10T10:00:00Z"><w:r><w:delText>应当</w:delText></w:r></w:del>' \
  + '<w:ins w:id="912" w:author="${REVIEWER}" w:date="2026-12-10T11:00:00Z">' + run('须') + '</w:ins>' + run('按期付款。') + '</w:p>'
body = ''.join('<w:p>' + run('F%d：填充段落。' % i) + '</w:p>' for i in range(5)) + w1 + '<w:p>' + run('W2：其他条款。') + '</w:p>'
doc = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + body + '</w:body></w:document>'
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, wordPath])

// Test-only worker action: park the caret at a paragraph/offset of the current view's model paragraphs.
const DEBUG = String.raw`
  debug_caret(p) {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0, para = null;
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.index) { para = el; break; } k++; } }
    const c = text.createTextCursorByRange(para.getStart()); if (p.offset) c.goRight(p.offset, false);
    const vc = ctrl.getViewCursor(); vc.gotoRange(c, false); if (p.length) vc.goRight(p.length, true);
    return { success: true, selected: String(vc.getString()) };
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
  // The toolbar's two presses: press 1 selects (code MOVED_TO_NEXT_REVISION + identifier), press 2 sends it back.
  const press = (action, expectedIdentifier) => exec('resolve_revision_at_cursor', expectedIdentifier ? { action, expectedIdentifier } : { action })
  const resolveHere = async (action) => {
    const r1 = await press(action)
    if (r1 && r1.success === true) return r1
    assert.equal(r1 && r1.code, 'MOVED_TO_NEXT_REVISION', 'press 1: ' + JSON.stringify(r1))
    const r2 = await press(action, r1.identifier)
    assert.equal(r2 && r2.success, true, 'press 2: ' + JSON.stringify(r2))
    return r2
  }
  // My own one-character deletion in P1, accepted with the toolbar (two presses: the caret touches it). Final view
  // hides it, so that case sets it up in Inline view and switches afterwards.
  const loadAndAcceptMine = async (view) => {
    assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
    await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view === 'final' ? 'all' : view })
    const p1 = (await read()).findIndex(t => t.startsWith('第一段'))
    await ok('debug_caret', { index: p1, offset: 4 }); await ok('delete_backward', {})
    await ok('debug_caret', { index: p1, offset: 3 })
    await resolveHere('accept')
    if (view === 'final') await ok('set_revision_view', { mode: 'final' })
    return p1
  }
  // Caret on plain text before the reviewer's mark (P2): every press 1 changes nothing in the file. Master resolved the
  // mark here. Each press starts from a freshly placed caret (a real press 1 would leave the mark selected).
  for (const view of ['margin', 'balloons', 'final', 'all']) for (const accept of [true, false]) {
    await check(`${view} tracked: ${accept ? 'after accepting my deletion at the cursor' : 'no accept first (control)'}, Reject and Accept on plain P2 text change nothing`, async () => {
      if (accept) await loadAndAcceptMine(view)
      else {
        assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
        await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      }
      const before = await saved()
      assert.equal(markOf(before), REVIEWER, "before: the reviewer's paragraph-mark deletion is pending")
      for (const action of ['reject', 'accept']) {
        const p2 = (await read()).findIndex(t => t.startsWith('第二段'))
        await ok('debug_caret', { index: p2, offset: 2 })
        const r = await press(action)
        assert.equal(r && r.success, false, `${action} with the caret on plain text must not resolve anything: ${JSON.stringify(r)}`)
        assert.equal(r.code, view === 'final' ? 'HIDDEN_IN_FINAL_VIEW' : 'MOVED_TO_NEXT_REVISION', `${action}: code`)
        assert.deepEqual(await saved(), before, `${action}: the saved file is unchanged`)
      }
    })
  }
  // QA's sequence: accept my deletion at the caret, then press Reject (or Accept) without moving. The caret is on no
  // change, and the next one is the reviewer's mark. Press 1 only selects it (nothing in the file changes); press 2
  // (with press 1's identifier, as the toolbar sends it) resolves exactly that change, and nothing else. Master
  // resolved the reviewer's mark on press 1. Final view hides the mark: both presses refuse.
  for (const view of ['margin', 'balloons', 'final', 'all']) for (const action of ['reject', 'accept']) {
    await check(`${view} tracked: accept at the caret, then ${action} without moving: ${view === 'final' ? 'both presses refuse the hidden mark deletion' : `press 1 only selects the reviewer's mark, press 2 ${action}s exactly it`}`, async () => {
      await loadAndAcceptMine(view)
      const before = await saved()
      assert.equal(markOf(before), REVIEWER, "before: the reviewer's paragraph-mark deletion is pending")
      const r1 = await press(action)
      assert.equal(r1 && r1.success, false, `press 1 resolves nothing: ${JSON.stringify(r1)}`)
      assert.deepEqual(await saved(), before, "press 1: the saved file is unchanged (the reviewer's mark is untouched)")
      if (view === 'final') {
        assert.equal(r1.code, 'HIDDEN_IN_FINAL_VIEW', 'Final view refuses the hidden mark deletion')
        const r2 = await press(action, r1.identifier)
        assert.equal(r2 && r2.code, 'HIDDEN_IN_FINAL_VIEW', 'press 2 refuses too')
        assert.deepEqual(await saved(), before, 'press 2: the saved file is unchanged')
        return
      }
      assert.equal(r1.code, 'MOVED_TO_NEXT_REVISION', 'press 1 says it selected a change')
      assert.equal(r1.type, 'Delete', 'press 1 selected the mark deletion')
      const r2 = await press(action, r1.identifier)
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
  // Review must-fix 1: a caret that only touches the reviewer's mark deletion (P4 offset 0: Home / click at the line
  // start; the end of P3; the join point in Margin view) is not on it: press 1 changes nothing, press 2 resolves it.
  for (const [view, where] of [['all', 'P4 offset 0'], ['all', 'end of P3'], ['margin', 'P4 offset 0'], ['margin', 'end of P3'], ['balloons', 'end of P3']]) {
    for (const action of ['reject', 'accept']) {
      await check(`${view} tracked: caret at ${where} touching the reviewer's mark: ${action} press 1 changes nothing, press 2 ${action}s exactly it`, async () => {
        assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
        await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
        const paras = await read()
        const before = await saved()
        if (where === 'P4 offset 0') {
          const p4 = paras.findIndex(t => t.startsWith('第四段'))
          // Margin view may join P3 and P4 into one model paragraph: then P4's start is right after P3's text.
          if (p4 >= 0) await ok('debug_caret', { index: p4, offset: 0 })
          else await ok('debug_caret', { index: paras.findIndex(t => t.startsWith('第三段')), offset: P3.length })
        } else await ok('debug_caret', { index: paras.findIndex(t => t.startsWith('第三段')), offset: P3.length })
        const r1 = await press(action)
        assert.equal(r1 && r1.success, false, `press 1 resolves nothing: ${JSON.stringify(r1)}`)
        assert.equal(r1.code, 'MOVED_TO_NEXT_REVISION')
        assert.deepEqual(await saved(), before, 'press 1: the saved file is unchanged')
        const r2 = await press(action, r1.identifier)
        assert.equal(r2 && r2.success, true, `press 2: ${JSON.stringify(r2)}`)
        const after = await saved()
        assert.equal(markOf(after), null, "press 2: the reviewer's mark deletion is resolved")
        assert.equal(after.length, action === 'reject' ? before.length : before.length - 1, 'press 2 resolved exactly the mark')
        assert.ok(after.every(p => p.mark === null && p.runs.every(r => r[0] === 'live')), 'press 2: nothing else left')
      })
    }
  }
  // Review should-fix 3: in W1 a word deleted by one reviewer touches another reviewer's insertion. In Margin and
  // Balloons the deleted word leaves the body and the caret at the join touches both. Press 1 changes nothing; press 2
  // with the identifier resolves exactly the change press 1 named, and the other one stays pending with its author.
  for (const view of ['margin', 'balloons']) for (const action of ['reject', 'accept']) {
    await check(`${view} tracked: caret at a deleted word touching another reviewer's insertion: ${action} press 1 changes nothing, press 2 resolves only the named change`, async () => {
      assert.equal((await exec('load_document', { name: 'word.docx', bytes: Array.from(fs.readFileSync(wordPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      const w1 = (await read()).findIndex(t => t.startsWith('W1'))
      const runsOf = (sv) => sv.find(p => p.runs.map(r => r[2]).join('').startsWith('W1')).runs.filter(r => r[0] !== 'live')
      const before = await saved()
      assert.deepEqual(runsOf(before), [['del', OTHER, '应当'], ['ins', REVIEWER, '须']], 'fixture: both changes pending')
      await ok('debug_caret', { index: w1, offset: 'W1：甲方'.length })
      const r1 = await press(action)
      assert.equal(r1 && r1.code, 'MOVED_TO_NEXT_REVISION', `press 1: ${JSON.stringify(r1)}`)
      assert.deepEqual(await saved(), before, 'press 1: the saved file is unchanged')
      const r2 = await press(action, r1.identifier)
      assert.equal(r2 && r2.success, true, `press 2: ${JSON.stringify(r2)}`)
      const left = runsOf(await saved())
      const named = r1.type === 'Delete' ? 'del' : 'ins'
      assert.deepEqual(left, before.find(p => p.runs.map(r => r[2]).join('').startsWith('W1')).runs.filter(r => r[0] !== 'live' && r[0] !== named),
        `press 2 resolved only the ${named} press 1 named; the other stays pending with its author`)
    })
  }
  // Review r2 S5: the signed-in user's own change, the only one touching the caret, resolves in one press: a
  // deletion in Margin view (no width there), a deletion with the caret inside it (Inline), an insertion right after
  // typing it (caret at its end). Other authors' changes keep the two presses (rows above).
  const ME = 'E2E Lawyer'
  const loadAsMe = async (view) => {
    assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)), authorName: ME })).kind, 'writer')
    await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
    return (await read()).findIndex(t => t.startsWith('第一段'))
  }
  const p1Clean = (sv) => sv.some(p => p.runs.map(r => r[2]).join('') === '第一段：甲方应按期付款。' && !p.runs.some(r => r[0] !== 'live'))
  for (const view of ['margin', 'all']) {
    await check(`${view} tracked: Reject at my own deletion rejects exactly it in one press`, async () => {
      const p1 = await loadAsMe(view)
      await ok('debug_caret', { index: p1, offset: 5 }); await ok('delete_backward', {}); await ok('delete_backward', {})
      await ok('debug_caret', { index: p1, offset: view === 'all' ? 4 : 3 })   // Inline: inside it; Margin: at it
      const r = await press('reject')
      assert.equal(r && r.success, true, 'one press: ' + JSON.stringify(r))
      const sv = await saved()
      assert.equal(markOf(sv), REVIEWER, "the reviewer's paragraph-mark deletion is untouched")
      assert.ok(p1Clean(sv), 'P1 is back, untracked')
    })
    await check(`${view} tracked: Accept right after typing my insertion accepts exactly it in one press`, async () => {
      const p1i = await loadAsMe(view)
      await ok('debug_caret', { index: p1i, offset: 3 }); await ok('replace_selection', { text: '本' })
      const r = await press('accept')
      assert.equal(r && r.success, true, 'one press: ' + JSON.stringify(r))
      const sv = await saved()
      assert.equal(markOf(sv), REVIEWER, "the reviewer's paragraph-mark deletion is untouched")
      const p1 = sv.find(p => p.runs.map(r => r[2]).join('').startsWith('第一段'))
      assert.deepEqual([p1.runs.map(r => r[2]).join(''), p1.runs.filter(r => r[0] !== 'live')], ['第一段本：甲方应按期付款。', []], 'my insertion is accepted, untracked')
    })
  }
  // Review r2 M1: press 1 names another reviewer's deletion; the user then selects the touching insertion (a strict
  // hit). Press 2, even with press 1's identifier, resolves the selected insertion, never the named deletion.
  for (const action of ['reject', 'accept']) {
    await check(`all tracked: press 1 names a deletion, the user then selects the touching insertion: ${action} resolves the insertion only`, async () => {
      assert.equal((await exec('load_document', { name: 'word.docx', bytes: Array.from(fs.readFileSync(wordPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: 'all' })
      const w1 = (await read()).findIndex(t => t.startsWith('W1'))
      const runsOf = (sv) => sv.find(p => p.runs.map(r => r[2]).join('').startsWith('W1')).runs.filter(r => r[0] !== 'live')
      await ok('debug_caret', { index: w1, offset: 'W1：甲方'.length })   // at the start of 应当 (deleted)
      const r1 = await press(action)
      assert.equal(r1 && r1.code, 'MOVED_TO_NEXT_REVISION', 'press 1: ' + JSON.stringify(r1))
      assert.equal(r1.type, 'Delete', 'press 1 names the deletion')
      const sel = await ok('debug_caret', { index: w1, offset: 'W1：甲方应当'.length, length: 1 })
      assert.equal(sel.selected, '须', 'the user selected the inserted word')
      const r2 = await press(action, r1.identifier)
      assert.equal(r2 && r2.success, true, 'press 2: ' + JSON.stringify(r2))
      assert.deepEqual(runsOf(await saved()), [['del', OTHER, '应当']], `the insertion was ${action}ed; the other reviewer's deletion is still pending`)
    })
  }
  // Review r2 S1: a caller that does not send the identifier (plugin / web) confirms with the same second call; a
  // click elsewhere between the presses voids press 1 (press 2 selects again and resolves nothing).
  for (const view of ['margin', 'all']) {
    await check(`${view} tracked: caret at the end of P3: a second identical call without the identifier rejects the mark; a click between the presses voids press 1`, async () => {
      assert.equal((await exec('load_document', { name: 'reviewer.docx', bytes: Array.from(fs.readFileSync(docPath)) })).kind, 'writer')
      await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view })
      const p3 = (await read()).findIndex(t => t.startsWith('第三段'))
      const before = await saved()
      await ok('debug_caret', { index: p3, offset: P3.length })
      const r1 = await press('reject')
      assert.equal(r1 && r1.code, 'MOVED_TO_NEXT_REVISION')
      await ok('debug_caret', { index: p3 - 1, offset: 2 })                 // click in P2
      await ok('debug_caret', { index: p3, offset: P3.length - 2 })         // then into P3, off the mark
      const r2 = await press('reject', r1.identifier)
      assert.equal(r2 && r2.code, 'MOVED_TO_NEXT_REVISION', 'after a click, press 2 only selects again: ' + JSON.stringify(r2))
      assert.deepEqual(await saved(), before, 'nothing resolved')
      const r3 = await press('reject')   // the same call again, no identifier, caret left where press 2 put it
      assert.equal(r3 && r3.success, true, 'second identical call: ' + JSON.stringify(r3))
      assert.equal(markOf(await saved()), null, "the reviewer's mark deletion is rejected")
    })
  }
} finally {
  await browser.close(); server.close()
}
console.log(failures ? `resolve-at-cursor-target: ${failures} failed` : 'resolve-at-cursor-target: all passed')
process.exit(failures ? 1 : 0)
