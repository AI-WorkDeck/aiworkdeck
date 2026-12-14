#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2237, real engine: the user's Final view. It used to take every tracked deletion out of the document model,
// so undoing a deletion over several paragraphs put text back in the wrong place, or never came back
// (EDITOR_RESULT_TIMEOUT). Final now hides the changes in the layout only. Judged on the whole exported docx:
//  - deleting / pasting over a selection that crosses paragraphs: undo gives the original file, redo the edited one;
//  - the file saved from Final is the file saved from All Markup (no revision lost, no w:revisionView);
//  - copying and finding in Final never hand back a hidden deleted word; a right-click there keeps the host menu;
//  - Replace/paste over a selection with a hidden deletion in it edits the characters shown (服[甲]务协议 -> 采购协议);
//  - the caret position kept for an engine renewal, comment positions and Resolve work with hidden deletions before them;
//  - Final survives an AI read, a save and an accept.
// Fixture tracked-1000.docx: every paragraph holds one w:ins and one w:del by another reviewer.
//
// Run:  npm run test:lowa-final-view-undo   (from frontend/). SHOTS=<dir> also writes screenshots.
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const AdmZip = createRequire(import.meta.url)('adm-zip')

const DEBUG = String.raw`
  debug_fvu_select(p) {
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0; const at = {};
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.a) at.a = el; if (k === p.b) { at.b = el; break; } k++; } }
    const a = text.createTextCursorByRange(at.a.getStart()); a.goRight(p.ao, false);
    const b = text.createTextCursorByRange(p.bo < 0 ? at.b.getEnd() : at.b.getStart()); if (p.bo > 0) b.goRight(p.bo, false);
    const vc = ctrl.getViewCursor(); vc.gotoRange(a, false); if (p.a !== p.b || p.ao !== p.bo) vc.gotoRange(b, true);   // an empty extension would eat the next key
    return { success: true, view: String(vc.getString()), model: String(ctrl.getSelection().getByIndex(0).getString()) };
  },
  debug_fvu_state() { return { success: true, display: Number(xModel.getPropertyValue('RedlineDisplayType')), model: !!xModel.getPropertyValue('ShowChanges'), layout: typeof readLayoutShowChanges === 'function' ? readLayoutShowChanges() : null }; },
`
function patchServed(u, c) {
  if (u === '/office_thread.js') return Buffer.from(c.toString('utf8').replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  if (/^\/assets\/editor-.*\.js$/.test(u)) return Buffer.from(c.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, '$&,"debug_fvu_select","debug_fvu_state"'), 'utf8')
  return c
}

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail = '') => {
  console.log((ok ? 'PASS  ' : 'FAIL  ') + label + (!ok && detail ? '  — ' + detail : ''))
  if (!ok) failures++
}
const FIXTURE = Array.from(fs.readFileSync(new URL('./fixtures/tracked-1000.docx', import.meta.url)))
// 服[甲]务协议, 甲 deleted by another lawyer
const NAMED = (() => {
  const zip = new AdmZip(Buffer.from(FIXTURE)), run = (t, tag = 't') => `<w:r><w:${tag}>${t}</w:${tag}></w:r>`
  const p = `<w:p>${run('服')}<w:del w:id="90001" w:author="审阅人" w:date="2026-12-01T00:00:00Z">${run('甲', 'delText')}</w:del>${run('务协议')}</w:p>`
  zip.updateFile('word/document.xml', Buffer.from(zip.readAsText('word/document.xml').replace(/<w:p[ >][\s\S]*?<\/w:p>/, p), 'utf8'))
  return Array.from(zip.toBuffer())
})()
// three paragraphs; the mark between the second and the third is deleted by another lawyer
const MARK = (() => {
  const zip = new AdmZip(Buffer.from(FIXTURE)), p = (t, ppr = '') => `<w:p>${ppr}<w:r><w:t>${t}</w:t></w:r></w:p>`
  const gone = '<w:pPr><w:rPr><w:del w:id="90003" w:author="审阅人" w:date="2026-12-01T00:00:00Z"/></w:rPr></w:pPr>'
  zip.updateFile('word/document.xml', Buffer.from(zip.readAsText('word/document.xml').replace(/<w:p[ >][\s\S]*<\/w:p>/, p('第二段交货') + p('第三段争议提交仲裁', gone) + p('第四段自签署生效')), 'utf8'))
  return Array.from(zip.toBuffer())
})()
const parts = (bytes) => {
  const zip = new AdmZip(Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)))
  const doc = zip.readAsText('word/document.xml')
  // per paragraph: the deleted mark and every live/inserted/deleted run with its author; ids and rsids are noise
  const paras = (doc.match(/<w:p[ >][\s\S]*?<\/w:p>/g) || []).map((p) => {
    const ppr = (p.match(/<w:pPr>[\s\S]*?<\/w:pPr>/) || [''])[0], body = p.replace(/<w:pPr>[\s\S]*?<\/w:pPr>/, '')
    const who = (s) => (s.match(/w:author="([^"]*)"/) || [])[1]
    const text = (s, tag) => [...s.matchAll(new RegExp(`<w:${tag}(?: [^>]*)?>([^<]*)`, 'g'))].map((m) => m[1]).join('')
    const runs = []
    for (const [m] of body.matchAll(/<w:del [^>]*[^/]>[\s\S]*?<\/w:del>|<w:ins [^>]*[^/]>[\s\S]*?<\/w:ins>|<w:r[ >][\s\S]*?<\/w:r>/g)) {
      const kind = m.startsWith('<w:del ') ? 'del:' + who(m) : m.startsWith('<w:ins ') ? 'ins:' + who(m) : 'live'
      const t = text(m, kind.startsWith('del') ? 'delText' : 't')
      if (!t) continue
      if (runs.length && runs.at(-1)[0] === kind) runs.at(-1)[1] += t; else runs.push([kind, t])
    }
    const mark = ppr.match(/<w:(ins|del) [^>]*>/)
    return [mark ? mark[1] + ':' + who(mark[0]) : null, runs]
  })
  return { paras, json: JSON.stringify(paras), settings: zip.readAsText('word/settings.xml') || '' }
}
let page
const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(a + ' ' + JSON.stringify(r).slice(0, 200)); return r }
const saved = async () => parts((await ok('export_document', { name: 'saved.docx' })).bytes)
const shot = async (name) => { if (process.env.SHOTS) { fs.mkdirSync(process.env.SHOTS, { recursive: true }); await new Promise(r => setTimeout(r, 1200)); await page.screenshot({ path: path.join(process.env.SHOTS, name + '.png') }) } }
async function fresh(view, bytes = FIXTURE) {
  // a hung engine takes its page with it: every case gets its own
  if (page) await page.close().catch(() => {})
  page = await openEditor(browser)
  await ok('load_document', { name: 'tracked-1000.docx', bytes })
  await ok('set_track_changes', { on: true })
  const st = await ok('set_revision_view', { mode: view })
  check(`the host hears ${view}`, st.mode === view && (await ok('set_revision_view')).mode === view, JSON.stringify(st))
}
const firstDiff = (a, b) => { for (let i = 0; i < Math.max(a.paras.length, b.paras.length); i++) if (JSON.stringify(a.paras[i]) !== JSON.stringify(b.paras[i])) return `paragraph ${i}: ${JSON.stringify(a.paras[i])} -> ${JSON.stringify(b.paras[i])}`; return '' }

try {
  // 1. The card's shapes, by Backspace and by pasting over the selection.
  const SHAPES = { 'middle of one paragraph to the middle of the next': { a: 0, ao: 3, b: 1, bo: 3 }, 'over three paragraphs': { a: 0, ao: 3, b: 2, bo: 3 }, 'across one paragraph mark': { a: 0, ao: 3, b: 1, bo: 0 } }
  const EDITS = { 'Backspace': ['delete_backward', {}], 'type over': ['insert_at_cursor', { text: '改', replaceSelection: true }], 'paste over': ['replace_selection', { text: '改', clipboard: true }] }
  for (const [shape, sel] of Object.entries(SHAPES)) for (const [edit, [action, params]] of Object.entries(EDITS)) {
    const name = `Final, ${edit}, ${shape}`
    try {
      await fresh('final')
      const before = await saved()
      await ok('debug_fvu_select', sel)
      await ok(action, params)
      const after = await saved()
      check(`${name}: the edit is in the file`, after.json !== before.json)
      if (shape.startsWith('over') && edit === 'Backspace') await shot('final-3para-deleted')
      let steps = 0
      for (let i = 0; i < 4; i++) { const r = await exec('undo'); if (!r || r.success === false) { if (r && /TIMEOUT/i.test(JSON.stringify(r))) throw new Error('undo hangs'); break } steps++; if ((await saved()).json === before.json) break }
      const undone = await saved()
      check(`${name}: undo gives the original file`, undone.json === before.json, firstDiff(before, undone))
      check(`${name}: one undo is enough`, steps === 1, String(steps))
      if (shape.startsWith('over') && edit === 'Backspace') await shot('final-3para-undone')
      for (let i = 0; i < steps; i++) await ok('redo')
      const redone = await saved()
      check(`${name}: redo gives the edited file`, redone.json === after.json, firstDiff(after, redone))
      check(`${name}: still Final`, (await ok('set_revision_view')).mode === 'final')
    } catch (e) { check(`${name}: undo and redo come back`, false, String(e.message).slice(0, 160)) }
  }

  // 2. Same file from both views; nothing hidden is handed out; the view survives what else runs.
  await fresh('all')
  const inline = await saved()
  const sel = { a: 0, ao: 0, b: 0, bo: -1 }
  const mixed = await ok('debug_fvu_select', sel)
  const deleted = inline.paras[0][1].filter(([k]) => k.startsWith('del')).map(([, t]) => t)
  check('fixture: the first paragraph holds a tracked deletion, and All Markup selects it', deleted.length > 0 && mixed.model.includes(deleted[0]), JSON.stringify([deleted, mixed]))
  await ok('set_revision_view', { mode: 'final' })
  await shot('final')
  const fromFinal = await saved()
  check('the file saved from Final equals the one saved from All Markup', fromFinal.json === inline.json, firstDiff(inline, fromFinal))
  const hides = (x) => (x.settings.match(/<w:revisionView[^>]*>/) || [''])[0]
  check('the saved settings say the same about revisions from both views', hides(fromFinal) === hides(inline), JSON.stringify([hides(inline), hides(fromFinal)]))
  const live = inline.paras[0][1].filter(([k]) => !k.startsWith('del')).map(([, t]) => t).join('')
  await ok('debug_fvu_select', sel)
  const copied = (await ok('get_selection', { clipboard: true })).text
  check('copying in Final gives only the text shown', copied === live, JSON.stringify({ copied, live }))
  const hit = await ok('find_navigate', { keyword: live.slice(0, 12) })
  check('find in Final finds shown text', hit.found === true, JSON.stringify(hit))
  const ctx = await ok('get_document_text', { startParagraph: 0, maxParagraphs: 1, __agent: true })
  check('an AI read gives the final text', ctx.paragraphs[0].text === live, JSON.stringify(ctx.paragraphs[0]))
  check('Final is still hidden after a save, a search and an AI read', (await ok('set_revision_view')).mode === 'final' && (await ok('debug_fvu_state')).layout === false, JSON.stringify(await ok('debug_fvu_state')))
  const revs = (await ok('list_revisions', { limit: 500 })).revisions
  check('Final lists the revisions', revs.length > 100, String(revs.length))
  const before = (await ok('list_revisions', { limit: 500 })).total
  const r = await ok('resolve_revision', { index: revs[0].index, action: 'accept' })
  check('accepting one revision in Final works and keeps the view', r.success === true && (await ok('set_revision_view')).mode === 'final', JSON.stringify([before, r]))
  await ok('undo')
  const back = await saved()
  check('undoing that accept gives the original file', back.json === inline.json, firstDiff(inline, back))
  // Copy and the chat box read the selection as shown: paragraphs joined by a hidden deletion read as one line.
  const shownAcross = async (s) => { await ok('set_revision_view', { mode: 'all' }); await ok('debug_fvu_select', s); const m = (await ok('get_selection', { __agent: true })).text; await ok('set_revision_view', { mode: 'final' }); await ok('debug_fvu_select', s); return [m, (await ok('get_selection')).text] }
  for (const [name, s] of [['three paragraphs', { a: 0, ao: 2, b: 2, bo: 3 }], ['inside one paragraph', { a: 1, ao: 1, b: 1, bo: 6 }]]) {
    const [agent, host] = await shownAcross(s)
    check(`selection read in Final over ${name} equals the final text`, host.length > 0 && host === agent, JSON.stringify({ agent, host }))
  }
  // dev-board#2247: Delete at the end of the paragraph before one whose mark another lawyer deleted takes that mark only.
  await fresh('final', MARK)
  const m0 = await saved()
  check('fixture: the second paragraph mark is deleted by another lawyer', m0.paras[1][0] === 'del:审阅人', JSON.stringify(m0.paras))
  await ok('debug_fvu_select', { a: 0, ao: 5, b: 0, bo: 5 })
  await ok('delete_forward')
  const m1 = await saved()
  check('Delete before that paragraph deletes the mark and no text', JSON.stringify(m1.paras.slice(0, 3).map(p => p[1])) === JSON.stringify(m0.paras.slice(0, 3).map(p => p[1])) && /^del:/.test(m1.paras[0][0] || '') && m1.paras[1][0] === 'del:审阅人', JSON.stringify(m1.paras.slice(0, 3)))
  await ok('undo')
  check('undo gives that file back', (await saved()).json === m0.json)
  // 服[甲]务协议 with 甲 deleted: replacing the shown 服务协议 must give 采购协议 and touch no other character.
  await fresh('all', NAMED)
  await ok('set_revision_view', { mode: 'final' })
  await ok('debug_fvu_select', { a: 0, ao: 0, b: 0, bo: -1 })
  const title = (await ok('get_selection')).text
  check('Final shows 服务协议', title === '服务协议', title)
  await ok('replace_selection', { text: '采购协议' })
  const bought = (await saved()).paras[0][1].filter(([k]) => !k.startsWith('del')).map(([, t]) => t).join('')
  check('replacing 服务协议 with 采购协议 over a hidden 甲 gives 采购协议', bought === '采购协议', bought)
  check('the other lawyer\'s deletion of 甲 is still in the file', JSON.stringify((await saved()).paras[0][1]).includes('["del:审阅人","甲"]'), JSON.stringify((await saved()).paras[0]))
  // a hidden deletion in the middle of the selection: the view counts the text shown, the model counts the deletion too
  await fresh('all')
  const p0 = (await saved()).paras[0][1].filter(([k]) => !k.startsWith('del')).map(([, t]) => t).join('')
  await ok('debug_fvu_select', { a: 0, ao: 6, b: 0, bo: 10 })   // a tracked deletion of four characters
  await ok('delete_backward')
  const shownOf = async () => (await saved()).paras[0][1].filter(([k]) => !k.startsWith('del')).map(([, t]) => t).join('')
  const cut = p0.slice(0, 6) + p0.slice(10)
  check('fixture: a deletion in the middle of the paragraph', (await shownOf()) === cut, await shownOf())
  await ok('debug_fvu_select', { a: 0, ao: 4, b: 0, bo: 16 })
  await ok('add_comment_at_selection', { comment: '核对' })
  await ok('set_revision_view', { mode: 'final' })
  const listed = (await ok('list_comments')).comments.find((c) => c.content === '核对'), inFinal = (await ok('list_revisions', { limit: 500 })).revisions.find((x) => x.paraKey === listed.paraKey && x.type === 'Delete')
  check('a comment in Final shows its final text and sits on the same positions as the revisions', listed.anchorText === cut.slice(4, 12) && !!inFinal && inFinal.start >= listed.start && inFinal.end <= listed.end, JSON.stringify([listed, inFinal]))
  const seqs = await ok('list_comments')
  const done = await exec('set_comment_resolved', { id: listed.id, index: listed.index, resolved: true, revision: seqs.revision, documentSeq: seqs.documentSeq, expectedComment: { id: listed.id, author: listed.author, content: listed.content, timestamp: listed.timestamp, anchorText: listed.anchorText, resolved: false } })
  check('that comment can be resolved in Final', done.success === true, JSON.stringify(done))
  await ok('debug_fvu_select', { a: 0, ao: 0, b: 0, bo: 40 })
  const marked = (await ok('get_selection')).text, at = 12, want = marked.slice(0, at) + '改' + marked.slice(at + 1)
  await ok('replace_selection', { text: want })
  check('replacing over a hidden deletion edits the character shown', (await shownOf()) === want + cut.slice(marked.length), JSON.stringify([want, await shownOf()]))
  await ok('restore_view_position', { paragraph: 0, offset: 20 })
  const pos = await ok('get_view_position')
  check('the caret kept for an engine renewal comes back to the same place', pos.paragraph === 0 && pos.offset === 20, JSON.stringify(pos))
  // the lawyer scrolls away from the caret: an autosave or an AI read in Final must not pull the page back (dev-board#604)
  await ok('select_paragraph', { index: 0 }); await ok('collapse_selection', { to: 'start' })
  const view = async () => (await ok('get_review_layout', { fresh: false })).view
  const box = await page.evaluate(() => { const b = document.getElementById('qtcanvas').getBoundingClientRect(); return { x: b.x + b.width / 2, y: b.y + b.height / 2 } })
  const caret = (await view()).caretX
  await page.mouse.move(box.x, box.y)
  for (let i = 0; i < 8; i++) { await page.mouse.wheel({ deltaY: 400 }); await new Promise((res) => setTimeout(res, 100)) }
  await new Promise((res) => setTimeout(res, 400))
  const away = (await view()).top
  check('fixture: scrolled away from the caret', away > 5000, String(away))
  await saved()
  check('a save in Final does not scroll the page', (await view()).top === away, JSON.stringify([away, (await view()).top]))
  await ok('get_document_text', { __agent: true, startParagraph: 0, maxParagraphs: 5 })
  check('an AI read in Final does not scroll the page', (await view()).top === away, JSON.stringify([away, (await view()).top]))
  await ok('get_selection', {})
  check('reading the selection in Final does not scroll the page', (await view()).top === away, JSON.stringify([away, (await view()).top]))
  check('the caret stays where it was drawn', (await view()).caretX === caret, JSON.stringify([caret, (await view()).caretX]))
  await ok('set_revision_view', { mode: 'all' })
  const end = await ok('debug_fvu_state')
  check('All Markup shows the changes again', end.layout === true && end.model === true, JSON.stringify(end))
  await shot('all-after-final')
} catch (e) { check('the second group ran to its end', false, String(e.stack || e).slice(0, 300)) } finally { await browser.close(); server.close() }
console.log(failures ? `\n${failures} FAILED` : '\nall passed')
process.exit(failures ? 1 : 0)
