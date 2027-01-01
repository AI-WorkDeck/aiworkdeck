#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2183, #2212, #2247, real engine, judged on the exported docx (text, w:ins/w:del with authors, deleted
// paragraph marks, w:commentRangeStart/End and references):
//  - #2183: deleting all the text of a comment keeps the comment's range; undo gives the original file back. The range
//    also survives opening in and switching to the views that move deleted text beside the page;
//  - #2212: there, undo then redo after another reviewer's deletion must come back, with the caret at the edit;
//  - fast typing, Backspace, bold and a table cell selection give in Balloons and Margin what they give inline;
//  - #2212: what was typed in Final or All is undone after switching to Balloons or Margin, and the editor goes on working;
//  - there, what Writer's own commands record (menu Cut, Paste, Bold, Centre) is undone and redone, also after the view was
//    left, left and entered again, or the undo stack was full;
//  - #2247: Delete before a paragraph whose mark another lawyer deleted takes one paragraph mark and no text.
//
// Run:  npm run test:lowa-margin-undo-review-marks   (from frontend/). ONLY=<regex> runs some cases, OUT=<dir> keeps the files.
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const AdmZip = createRequire(import.meta.url)('adm-zip')

const DEBUG = String.raw`
  debug_mur_select(p) {   // paragraph and character offsets; -1 = end of the paragraph
    const text = xModel.getText(), en = text.createEnumeration(); let k = 0; const at = {};
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) { if (k === p.a) at.a = el; if (k === p.b) { at.b = el; break; } k++; } }
    const put = (el, n) => { const c = text.createTextCursorByRange(el.getStart()); c.gotoStartOfParagraph(false); if (n < 0) c.gotoEndOfParagraph(false); else if (n > 0) c.goRight(n, false); return c; };
    const a = put(at.a, p.ao), b = put(at.b, p.bo), vc = ctrl.getViewCursor();
    vc.gotoRange(a, false); if (p.a !== p.b || p.ao !== p.bo) vc.gotoRange(b, true);
    return { success: true, view: String(vc.getString()) };
  },
  // what Writer's own menu does: the frame's dispatch, interceptors included
  debug_mur_native(p) { const h = { val: new css.util.URL({ Complete: p.url }) }; css.util.URLTransformer.create(context).parseStrict(h); const url = h.val, d = ctrl.getFrame().queryDispatch(url, '', 0); if (d) d.dispatch(url, []); return { success: !!d }; },
  debug_mur_cells(p) { ctrl.select(xModel.getTextTables().getByIndex(0).getCellRangeByName(p.range)); return { success: true }; },
`
function patchServed(u, c) {
  // a selection made by the test is not an edit: keep it out of the undo stack
  if (u === '/office_thread.js') return Buffer.from(c.toString('utf8').replace('const EXEC = {', 'const EXEC = {\n' + DEBUG).replace("new Set(['undo', 'redo', 'set_track_changes', 'cancel'", "$&, 'debug_mur_select', 'debug_mur_cells', 'debug_mur_native'"), 'utf8')
  if (/^\/assets\/editor-.*\.js$/.test(u)) return Buffer.from(c.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, '$&,"debug_mur_select","debug_mur_cells","debug_mur_native"'), 'utf8')
  return c
}

// ---- fixtures
const WHO = '审阅人', D = `w:author="${WHO}" w:date="2026-12-01T00:00:00Z"`
let id = 900
const run = (t, tag = 't') => `<w:r><w:${tag} xml:space="preserve">${t}</w:${tag}></w:r>`
const del = (t) => `<w:del w:id="${id++}" ${D}>${run(t, 'delText')}</w:del>`, ins = (t) => `<w:ins w:id="${id++}" ${D}>${run(t)}</w:ins>`
const para = (x, markDeleted) => `<w:p>${markDeleted ? `<w:pPr><w:rPr><w:del w:id="${id++}" ${D}/></w:rPr></w:pPr>` : ''}${x}</w:p>`
const comment = (n, x) => `<w:commentRangeStart w:id="${n}"/>${x}<w:commentRangeEnd w:id="${n}"/><w:r><w:commentReference w:id="${n}"/></w:r>`
function docx(paras, comments = 0) {
  const z = new AdmZip(), add = (n, s) => z.addFile(n, Buffer.from('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>' + s))
  const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', PK = 'http://schemas.openxmlformats.org/package/2006', OD = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships', WM = 'application/vnd.openxmlformats-officedocument.wordprocessingml'
  add('[Content_Types].xml', `<Types xmlns="${PK}/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="${WM}.document.main+xml"/><Override PartName="/word/comments.xml" ContentType="${WM}.comments+xml"/></Types>`)
  add('_rels/.rels', `<Relationships xmlns="${PK}/relationships"><Relationship Id="r1" Type="${OD}/officeDocument" Target="word/document.xml"/></Relationships>`)
  add('word/_rels/document.xml.rels', `<Relationships xmlns="${PK}/relationships"><Relationship Id="r1" Type="${OD}/comments" Target="comments.xml"/></Relationships>`)
  add('word/document.xml', `<w:document ${W}><w:body>${paras.join('')}<w:sectPr/></w:body></w:document>`)
  add('word/comments.xml', `<w:comments ${W}>${Array.from({ length: comments }, (_, n) => `<w:comment w:id="${n}" ${D} w:initials="S"><w:p>${run('批注' + n)}</w:p></w:comment>`).join('')}</w:comments>`)
  return Array.from(z.toBuffer())
}
const COMMENT = docx([para(run('第一段正文。')), para(run('前文') + comment(0, run('被批注文字')) + run('后文')), para(run('第三段正文。'))], 1)
const ON_DELETED = docx([para(run('首段')), para(run('前') + comment(0, del('全删')) + run('中') + comment(1, run('半') + del('删')) + run('后')), para(run('末段'))], 2)
const PRICE = docx([para(run('买卖合同')), para(run('第一条 标的')), para(run('出卖人应交付') + del('五百') + ins('六百') + run('把约定型号的办公椅。')), para(run('第二条 价款')), para(run('买受人应付') + del('十') + ins('八') + run('万元。'))])
const TABLE = docx([para(run('表前') + del('删去') + run('文字')), `<w:tbl><w:tblPr><w:tblW w:w="6000" w:type="dxa"/></w:tblPr><w:tblGrid>${'<w:gridCol w:w="2000"/>'.repeat(3)}</w:tblGrid>${['一', '二', '三'].map((r) => `<w:tr>${['甲', '乙', '丙'].map((c) => `<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr>${para(run(c + r))}</w:tc>`).join('')}</w:tr>`).join('')}</w:tbl>`, para(run('表后'))])
const MARK = docx([para(run('第一段')), para(run('第二段交货')), para(run('第三段争议提交仲裁'), true), para(run('第四段自签署生效'))])

// ---- the exported file as one string per paragraph: {del:who|text}, {ins:who|text}, [n and n] comment range, *n reference
function read(bytes) {
  const xml = new AdmZip(Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes))).readAsText('word/document.xml')
  return (xml.match(/<w:p[ >][\s\S]*?<\/w:p>/g) || []).map((p) => {
    const ppr = (p.match(/<w:pPr>[\s\S]*?<\/w:pPr>/) || [''])[0], mark = ppr.match(/<w:(ins|del) [^>]*w:author="([^"]*)"/)
    let out = '', open = null, last = null
    for (const m of p.replace(/<w:pPr>[\s\S]*?<\/w:pPr>/, '').matchAll(/<w:(del|ins) [^>]*?w:author="([^"]*)"[^>]*?(\/?)>|<\/w:(del|ins)>|<w:(?:t|delText)(?: [^>]*)?>([^<]*)<|<w:commentRange(Start|End) [^>]*?w:id="(\d+)"|<w:commentReference [^>]*?w:id="(\d+)"|<w:b\/>/g)) {
      if (m[1]) { if (!m[3]) open = `${m[1]}:${m[2]}` } else if (m[4]) open = null
      else if (m[5]) { if (open !== last) { out += (last ? '}' : '') + (open ? `{${open}|` : ''); last = open } out += m[5] }
      else if (m[6]) out += m[6] === 'Start' ? `[${m[7]}` : `${m[7]}]`
      else if (m[8]) out += `*${m[8]}`
      else if (m[0] === '<w:b/>') out += '•'
    }
    return out + (last ? '}' : '') + (mark ? ` ¶${mark[1]}:${mark[2]}` : '')
  })
}
const plain = (paras) => paras.map((p) => p.replace(/\{del:[^|]*\|[^}]*\}/g, '').replace(/\{ins:[^|]*\||\}|\[\d|\d\]|\*\d|•/g, ''))

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0, ran = 0, page = null, current = ''
const check = (label, ok, detail = '') => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${current}: ${label}${!ok && detail ? '  — ' + detail : ''}`); if (!ok) failures++ }
const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(`${a} ${JSON.stringify(r).slice(0, 200)}`); return r }
const select = (a, ao, b = a, bo = ao) => ok('debug_mur_select', { a, ao, b, bo })
const load = async (bytes, view) => { await ok('load_document', { name: 'review.docx', bytes }); await ok('set_track_changes', { on: true }); await ok('set_revision_view', { mode: view }) }
let files = 0
const saved = async (step) => {
  const { bytes } = await ok('export_document', { name: 'saved.docx' })
  if (process.env.OUT) { const dir = path.join(process.env.OUT, current.replace(/[^\p{L}\p{N}]+/gu, '-')); fs.mkdirSync(dir, { recursive: true }); fs.writeFileSync(path.join(dir, `${++files}-${step}.docx`), Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes))) }
  return read(bytes)
}
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
const diff = (want, got) => { const i = [...Array(Math.max(want.length, got.length)).keys()].find((k) => want[k] !== got[k]); return `paragraph ${i}: want ${want[i]} got ${got[i]}` }
const keys = async (list) => { await page.bringToFront(); await page.focus('[data-lo-ime]'); for (const k of list) await page.keyboard.press(k); await new Promise((r) => setTimeout(r, 600)); await ok('get_doc_kind') }
// edit, then undo to the original file and redo to the edited one; returns the edited file
async function roundTrip(edit, steps = 1) {
  const before = await saved('before')
  await edit()
  const after = await saved('after')
  check('the edit is in the file', !same(before, after))
  for (let i = 0; i < steps; i++) await ok('undo')
  const undone = await saved('undone')
  check(`${steps} undo gives the original file`, same(before, undone), diff(before, undone))
  for (let i = 0; i < steps; i++) await ok('redo')
  const redone = await saved('redone')
  check(`${steps} redo gives the edited file`, same(after, redone), diff(after, redone))
  return after
}
async function scenario(name, fn) {
  if (process.env.ONLY && !new RegExp(process.env.ONLY).test(name)) return
  current = name; ran++
  try { if (!page) page = await openEditor(browser); await fn() } catch (e) {
    check('the editor answers to the end', false, String(e.message).slice(0, 200))
    if (page) await Promise.race([page.close().catch(() => {}), new Promise((r) => setTimeout(r, 5000))])   // a hung engine takes its page with it
    page = null
  }
}

for (const view of ['balloons', 'margin', 'final', 'all']) {
  for (const [how, edit] of [['Backspace', () => keys(['Backspace'])], ['paste over', () => ok('replace_selection', { text: '甲方', clipboard: true })]]) {
    await scenario(`${view}, ${how} on all the text of a comment`, async () => {
      await load(COMMENT, view)
      await select(1, 2, 1, 7)
      const after = await roundTrip(edit)
      check('the comment keeps its range in the edited file', /\[0.*0\].*\*0/.test(after[1]), after[1])
    })
  }
  await scenario(`${view}, Backspace after another reviewer's deletion`, async () => {
    await load(PRICE, view)
    const at = (await ok('get_paragraph', { index: 2 })).text.indexOf('型号')
    await ok('select_paragraph', { index: 2 }); await ok('collapse_selection', { to: 'start' })
    for (let i = 0; i < at + 1; i++) await ok('move_cursor', { dir: 'right' })
    await roundTrip(() => keys(['Backspace']))
    await ok('insert_at_cursor', { text: '样' })
    const typed = plain(await saved('typed'))
    check('typing after redo goes where the edit was', typed[2] === '出卖人应交付六百把约定样号的办公椅。', JSON.stringify(typed))
  })
  await scenario(`${view}, Delete before a paragraph whose mark is deleted`, async () => {
    await load(MARK, view)
    await select(1, -1)
    const after = await roundTrip(() => keys(['Delete']))
    check('only the paragraph mark is deleted', after[1].startsWith('第二段交货 ¶del:') && after[2] === `第三段争议提交仲裁 ¶del:${WHO}` && after[3] === '第四段自签署生效', JSON.stringify(after))
  })
}

// Typed in one view, undone in another. Undone in place the first step changed nothing and the next one stopped the editor.
for (const from of ['final', 'all']) for (const to of ['balloons', 'margin']) for (const how of ['command', "Writer's own"]) {
  await scenario(`${from} to ${to}, two undos by ${how}, typing, saving`, async () => {
    const undo = () => ok(...(how === 'command' ? ['undo'] : ['debug_mur_native', { url: '.uno:Undo' }]))
    await load(PRICE, from)
    await select(3, -1)
    const before = await saved('before')
    for (const c of '甲乙丙') await ok('insert_at_cursor', { text: c })
    const typed = await saved('typed')
    check('the typed text is in the file', plain(typed)[3] === '第二条 价款甲乙丙', typed[3])
    await ok('set_revision_view', { mode: to })
    const switched = await saved('switched')
    check('switching the view keeps the file', same(typed, switched), diff(typed, switched))
    await undo()
    check('the first undo takes back the last character', plain(await saved('undo-1'))[3] === '第二条 价款甲乙')
    await undo()
    check('the second undo takes back the one before', plain(await saved('undo-2'))[3] === '第二条 价款甲')
    await ok('insert_at_cursor', { text: '丁' })
    const end = await saved('end')
    const want = before.map((p, i) => (i === 3 ? typed[3].replace('甲乙丙', '甲丁') : p))
    check('typing goes on, tracked, and nothing else in the file changed', same(want, end), diff(want, end))
  })
}

// Writer's own commands record in the margin view itself. Undone in the inline view such a step stopped the editor.
const NATIVE = {
  Cut: async () => { await select(3, 4, 3, 6); await native('.uno:Cut') },
  Paste: async () => { await select(3, 4, 3, 6); await native('.uno:Copy'); await select(1, -1); await native('.uno:Paste') },
  Bold: async () => { await select(3, 4, 3, 6); await native('.uno:Bold') },
  CenterPara: async () => { await select(3, 4); await native('.uno:CenterPara') },
}
const native = (url) => ok('debug_mur_native', { url })
// paragraph alignment is not in read(): compare it as well
const file = async () => { const { bytes } = await ok('export_document', { name: 'saved.docx' }); const raw = Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)); return [...read(raw), `centred ${(new AdmZip(raw).readAsText('word/document.xml').match(/<w:jc w:val="center"/g) || []).length}`] }
for (const view of ['balloons', 'margin']) for (const op of Object.keys(NATIVE)) for (const how of ['left and back', 'full stack', 'left to all', 'left to final']) {
  await scenario(`${view}, native ${op}, ${how}`, async () => {
    await load(PRICE, how === 'full stack' ? 'final' : 'all')
    if (how === 'full stack') { await select(0, 0); for (let i = 0; i < 104; i++) await ok('insert_at_cursor', { text: '一二三四五六七八九十'[i % 10] }) }
    await ok('set_revision_view', { mode: view })
    const before = await file()
    await NATIVE[op]()
    const after = await file()
    check('the command is in the file', !same(before, after))
    if (how !== 'full stack') await ok('set_revision_view', { mode: how === 'left to final' ? 'final' : 'all' })
    if (how === 'left and back') await ok('set_revision_view', { mode: view })
    for (const [step, want] of [['.uno:Undo', before], ['.uno:Redo', after], ['undo', before], ['redo', after], ['.uno:Undo', before]]) {
      if (step[0] === '.') await native(step); else await ok(step)
      const got = await file()
      check(`${step} gives the file as it was`, same(want, got), diff(want, got))
    }
    await select(4, -1); await ok('insert_at_cursor', { text: '丁' })
    check('typing goes on', plain(await file())[4].endsWith('丁'))
  })
}

// What each edit gives inline is the measure for the views that show deleted text beside the page.
const inline = {}
for (const view of ['all', 'balloons', 'margin']) {
  const compare = (key, got) => { if (view === 'all') inline[key] = got; else check('same file as the inline view', !!inline[key] && same(inline[key], got), inline[key] ? diff(inline[key], got) : 'the inline case did not run') }
  await scenario(`${view}, fast typing and Backspace`, async () => {
    await load(PRICE, view)
    await select(4, -1)
    const before = await saved('before')
    await keys([...'abcdef'])
    const typed = await saved('typed')
    check('every key is in the file, in order', plain(typed)[4] === '买受人应付八万元。abcdef', typed[4])
    let undone = typed   // the engine joins typed characters into fewer undo steps
    for (let i = 0; i < 6 && !same(undone, before); i++) { await ok('undo'); undone = await saved('undone') }
    check('undo gives the original file', same(before, undone), diff(before, undone))
    await load(PRICE, view)
    await select(3, -1)
    compare('keys', await roundTrip(() => keys(Array(5).fill('Backspace')), 5))
  })
  await scenario(`${view}, bold`, async () => {
    await load(PRICE, view)
    await select(3, 0, 3, 3)
    compare('bold', await roundTrip(() => ok('ui_command', { name: 'bold' })))
  })
  await scenario(`${view}, a selection of table cells`, async () => {
    await load(TABLE, view)
    await ok('debug_mur_cells', { range: 'A1:B2' })
    compare('cells', await roundTrip(() => ok('delete_backward')))
  })
}
for (const view of ['balloons', 'margin']) await scenario(`${view}, comments on deleted text`, async () => {
  await load(ON_DELETED, 'all')
  const want = await saved('all')
  check('fixture: both comments have a range', /\[0.*0\]/.test(want[1]) && /\[1.*1\]/.test(want[1]), want[1])
  await ok('set_revision_view', { mode: view })
  const switched = await saved('switched')
  check('switching to the view keeps the file', same(want, switched), diff(want, switched))
  await load(ON_DELETED, view)
  const opened = await saved('opened')
  check('opening in the view keeps the file', same(want, opened), diff(want, opened))
})

await Promise.race([browser.close(), new Promise((r) => setTimeout(r, 5000))]); server.close()
if (!ran) { console.log('no case ran'); failures++ }
console.log(failures ? `\n${failures} FAILED` : `\nall passed (${ran} cases)`)
process.exit(failures ? 1 : 0)
