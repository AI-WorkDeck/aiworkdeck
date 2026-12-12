#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Commands that write over a found range (AI anchor replace, find/replace, match delete, paragraph rewrite) must keep
// other reviewers' tracked changes that the current view hides (dev-board#2244, QA AI-3 on 0.94.2).
// Fixture = QA's AI-3 shape: P3 '第三段：争议提交仲' + another reviewer's deleted 裁 + a deleted paragraph mark (QA
// Reviewer), P4 = another reviewer's deleted 第 + '四段：本合同自签署之日起生效。'. In Final/margin/balloons the user
// sees '…仲四段…' as contiguous text; selecting it and asking the AI to delete it ran replace_at_position, which dropped
// the mark, 裁 and 第 and re-dated P4's live text. Judged on the saved .docx. Real engine, no model.
// Env: S_VIEWS=all,final,margin,balloons  S_OPS=<ids>
import { execFileSync } from 'node:child_process'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const FILL = 40, J = FILL + 2   // J = P3 (model index in All Markup)
const OTHER = 'Other Reviewer', QA = 'QA Reviewer', TAIL = '段：本合同自签署之日起生效。'
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-range-writes-hidden-'))
const fixture = path.join(dir, 'ai3.docx')
execFileSync('python3', ['-I', '-c', `
import zipfile, sys
from xml.sax.saxutils import escape
run = lambda t: '<w:r><w:t xml:space="preserve">' + escape(t) + '</w:t></w:r>'
dl = lambda i, t: '<w:del w:id="%d" w:author="${OTHER}" w:date="2026-12-10T09:00:00Z"><w:r><w:delText>%s</w:delText></w:r></w:del>' % (i, t)
mark = '<w:pPr><w:rPr><w:del w:id="901" w:author="${QA}" w:date="2026-12-10T10:00:00Z"/></w:rPr></w:pPr>'
paras = ['<w:p>' + run('F%d：填充段落。' % i) + '</w:p>' for i in range(${FILL})]
paras += ['<w:p>' + run('第一段：甲方应按期付款。') + '</w:p>', '<w:p>' + run('第二段：乙方应按期交货。') + '</w:p>']
paras += ['<w:p>' + mark + run('第三段：争议提交仲') + dl(902, '裁') + '</w:p>', '<w:p>' + dl(903, '第') + run('四${TAIL}') + '</w:p>']
paras += ['<w:p>' + run('第五段：未尽事宜另行协商。') + '</w:p>']
doc = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + ''.join(paras) + '</w:body></w:document>'
ct = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'
rels = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
with zipfile.ZipFile(sys.argv[1], 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', ct); z.writestr('_rels/.rels', rels); z.writestr('word/document.xml', doc)
`, fixture])

// Saved .docx, paragraphs J..J+2: paragraph-mark deletion author + runs [kind, author, text].
function savedParas(bytes) {
  const f = path.join(dir, 'saved.docx')
  fs.writeFileSync(f, Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)))
  return JSON.parse(execFileSync('python3', ['-I', '-c', `
import zipfile, re, sys, json
d = zipfile.ZipFile(sys.argv[1]).read('word/document.xml').decode()
out = []
for p in re.findall(r'<w:p[ >].*?</w:p>', d, re.S)[${J}:${J + 3}]:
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
const fmt = (ps) => ps.map(p => (p.mark ? `[mark:${p.mark}]` : '') + p.runs.map(r => r[0] === 'live' ? r[2] : `{${r[0]}:${r[1]}:${r[2]}}`).join('')).join(' ¶ ')
const textOf = (p, kind, author) => p.runs.filter(r => r[0] === kind && (author == null || r[1] === author)).map(r => r[2]).join('')

// The other reviewers' changes survive under their names; only 仲 and 四 leave the live text (deleted by the user or
// the AI); P4's remaining text stays live; replacement text (if any) is a tracked insertion; still two paragraphs.
function kept(ps) {
  const [p3, p4, p5] = ps
  assert.equal(p3.mark, QA, 'P3 paragraph-mark deletion kept under QA Reviewer (no join)')
  assert.equal(textOf(p3, 'del', OTHER), '裁', 'P3: the other reviewer\'s deleted 裁 kept')
  assert.equal(textOf(p4, 'del', OTHER), '第', 'P4: the other reviewer\'s deleted 第 kept')
  assert.equal(ps.flatMap(p => p.runs).filter(r => r[1] === QA).length, 0, 'no text re-attributed to QA Reviewer')
  assert.equal(textOf(p5, 'live'), '第五段：未尽事宜另行协商。', 'P5 untouched')
}
// Accept all / reject all of the saved P3+P4 (the mark deletion accepted joins them).
const acceptAll = (ps) => ps.slice(0, 2).map(p => p.runs.filter(r => r[0] !== 'del').map(r => r[2]).join('')).join('')
const rejectAll = (ps) => ps.slice(0, 2).map(p => p.runs.filter(r => r[0] !== 'ins').map(r => r[2]).join(''))
// modify_paragraph in a hidden view rewrites the joined paragraph: the redline may be coarse, the result must not be.
function judgeRewrite(ps, want) {
  kept(ps)
  assert.equal(acceptAll(ps), want, 'accept all = the requested paragraph')
  assert.deepEqual(rejectAll(ps), ['第三段：争议提交仲裁', '第四' + TAIL], 'reject all = the original')
}
function judge(ps, ins, mineWant = '仲四', p4Live = TAIL) {
  const [p3, p4, p5] = ps
  kept(ps)
  assert.equal(textOf(p3, 'live'), '第三段：争议提交', 'P3 live text: only 仲 removed')
  assert.equal(textOf(p4, 'live'), p4Live, 'P4 live text: only 四 removed, the rest stays live')
  const mine = ps.flatMap(p => p.runs.filter(r => r[0] === 'del' && r[1] !== OTHER && r[1] !== QA)).map(r => r[2]).join('')
  assert.equal(mine, mineWant, 'the user/AI deletion is exactly 仲 + 四')
  assert.equal(ps.flatMap(p => p.runs.filter(r => r[0] === 'ins')).map(r => r[2]).join(''), ins, 'tracked insertion')
}

const DEBUG = String.raw`
  debug_select_text(p) {   // from the first p.from hit's start to the first p.to hit's end (both unique in the fixture)
    const sd = xModel.createSearchDescriptor(); sd.setSearchString(p.from); const a = xModel.findFirst(sd);
    sd.setSearchString(p.to); const b = xModel.findFirst(sd);
    const vc = ctrl.getViewCursor(); vc.gotoRange(a.getStart(), false); vc.gotoRange(b.getEnd(), true);
    return { success: true, selected: String(vc.getString()) };
  },
`
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    if (!s.includes('const EXEC = {')) throw new Error('office_thread.js: anchor missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) {
    return Buffer.from(content.toString('utf8').replace("'get_hyperlink_at_cursor'", "'get_hyperlink_at_cursor','debug_select_text'")
      .replace('"get_hyperlink_at_cursor"', '"get_hyperlink_at_cursor","debug_select_text"'), 'utf8')
  }
  return content
}

// [id, run(exec helpers) -> result, inserted text expected]. Ops that find nothing must leave the file unchanged.
const R = '【改】'
const OPS = [
  ['anchor-del', async (h) => h.ok('replace_at_position', { anchor: await h.pointer(), newText: '', __agent: true }), ''],
  ['anchor-repl', async (h) => h.ok('replace_at_position', { anchor: await h.pointer(), newText: R, __agent: true }), R],
  ['delete_selection', async (h) => h.ok('delete_selection', {}), ''],
  ['replace_selection', async (h) => h.ok('replace_selection', { text: R }), R],
  ['find_replace', async (h) => h.exec('find_replace', { findText: '仲四', replaceText: R, replaceAll: true }), R],
  ['replace_nth_match', async (h) => h.exec('replace_nth_match', { findText: '仲四', matchIndex: 0, replaceText: R }), R],
  ['delete_match', async (h) => h.exec('delete_match', { findText: '仲四', matchIndex: 0 }), ''],
  ['delete_text', async (h) => h.exec('delete_text', { text: '仲四' }), ''],
  ['modify_paragraph', async (h) => {
    const shown = await h.read(), i = shown.findIndex(t => t.includes('仲'))
    return h.exec('modify_paragraph', { index: i, newText: shown[i].replace('仲', '').replace('四段', '段') })
  }, ''],
]
const VIEWS = (process.env.S_VIEWS || 'all,final,margin,balloons').split(',')
const ONLY = process.env.S_OPS ? new Set(process.env.S_OPS.split(',')) : null

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0, undoFails = 0
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.notEqual(r && r.success, false, a + ' ' + JSON.stringify(r)); return r }
  const read = async () => (await ok('get_document_text', { startParagraph: 0, maxParagraphs: 200 })).paragraphs.map(p => p.text)
  const pointer = async () => { const r = await ok('get_ai_pointer', {}); assert.equal(r.kind, 'selection'); assert.ok(r.anchorId, 'pointer anchor'); return r.anchorId }
  const saved = async () => savedParas((await ok('export_document', { name: 'saved.docx' })).bytes)
  const h = { exec, ok, read, pointer }
  for (const view of VIEWS) for (const [id, run, ins] of OPS) {
    if (ONLY && !ONLY.has(id)) continue
    const name = `${view} ${id}`
    try {
      assert.equal((await exec('load_document', { name: 'ai3.docx', bytes: Array.from(fs.readFileSync(fixture)) })).kind, 'writer')
      await ok('set_track_changes', { on: true })
      await ok('set_revision_view', { mode: view })
      await read()
      const sel = await ok('debug_select_text', { from: '仲', to: '四' })
      const before = await saved()
      const r = await run(h)
      const after = await saved()
      if (r && r.success === false) {   // a refusal is fine only when nothing changed
        assert.equal(fmt(after), fmt(before), 'refused, so the file must be unchanged')
        console.log(`  ok  ${name}: refused/nothing found, file unchanged (${String(r.message || r.error || '').slice(0, 60)})`)
        continue
      }
      if (fmt(after) === fmt(before) && id.match(/find|match|delete_text/)) { console.log(`  ok  ${name}: nothing found (selection '${sel.selected}'), file unchanged`); continue }
      try {
        if (id === 'modify_paragraph' && view === 'all') judge(after, ins, '仲', '四' + TAIL)   // P3 alone: only 仲 is in it
        else if (id === 'modify_paragraph') judgeRewrite(after, '第三段：争议提交' + TAIL)
        else judge(after, ins)
      } catch (e) { e.message += ' | saved: ' + fmt(after) + ' | pre: ' + fmt(before); throw e }
      // undo must give the pre-op file back (reported separately: multi-step undo here is db#2237 territory)
      try {
        await ok('undo', {})
        assert.equal(fmt(await saved()), fmt(before))
      } catch (e) { undoFails++; console.log(`  UNDO-DIFF ${name}: ${e.message.split('\n').slice(0, 3).join(' / ')}`) }
      console.log(`  ok  ${name}`)
    } catch (e) {
      failures++
      console.log(`  FAIL ${name}: ${e.message.split('\n').slice(0, 8).join(' / ')}`)
    }
  }
} finally {
  await browser.close().catch(() => {})
  server.close()
}
console.log(failures ? `range-writes-hidden-deletions: ${failures} failed (undo diffs: ${undoFails})` : `range-writes-hidden-deletions: all passed (undo diffs: ${undoFails})`)
process.exit(failures ? 1 : 0)
