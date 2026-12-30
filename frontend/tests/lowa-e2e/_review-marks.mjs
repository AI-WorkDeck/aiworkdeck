// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Shared by the review tests of this folder: small docx fixtures with revisions and comments, the
// exported docx read back as one string per paragraph, and edit / undo / redo round trips in the real engine.
// Importing it starts the server and the browser; a test ends with finish().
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
  debug_mur_cells(p) { ctrl.select(xModel.getTextTables().getByIndex(0).getCellRangeByName(p.range)); return { success: true }; },
  // what Writer's own context menu does: the frame's dispatch, interceptors included
  debug_mur_native(p) { const h = { val: new css.util.URL({ Complete: p.url }) }; css.util.URLTransformer.create(context).parseStrict(h); const url = h.val, d = ctrl.getFrame().queryDispatch(url, '', 0); if (d) d.dispatch(url, []); return { success: !!d }; },
`
function patchServed(u, c) {
  // a selection made by the test is not an edit: keep it out of the undo stack
  if (u === '/office_thread.js') return Buffer.from(c.toString('utf8').replace('const EXEC = {', 'const EXEC = {\n' + DEBUG).replace("return action === 'cancel' ||", "return /^debug_mur_/.test(action) || action === 'cancel' ||").replace("new Set(['undo', 'redo', 'set_track_changes', 'cancel'", "$&, 'debug_mur_select', 'debug_mur_cells', 'debug_mur_native'"), 'utf8')
  if (/^\/assets\/editor-.*\.js$/.test(u)) return Buffer.from(c.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, '$&,"debug_mur_select","debug_mur_cells","debug_mur_native"'), 'utf8')
  return c
}

// ---- fixtures
export const WHO = '审阅人'
const by = (who) => `w:author="${who}" w:date="2026-12-01T00:00:00Z"`, D = by(WHO)
let id = 900
export const run = (t, tag = 't') => `<w:r><w:${tag} xml:space="preserve">${t}</w:${tag}></w:r>`
export const del = (t, who = WHO) => `<w:del w:id="${id++}" ${by(who)}>${run(t, 'delText')}</w:del>`, ins = (t, who = WHO) => `<w:ins w:id="${id++}" ${by(who)}>${run(t)}</w:ins>`
export const para = (x, markDeleted) => `<w:p>${markDeleted ? `<w:pPr><w:rPr><w:del w:id="${id++}" ${D}/></w:rPr></w:pPr>` : ''}${x}</w:p>`
export const comment = (n, x) => `<w:commentRangeStart w:id="${n}"/>${x}<w:commentRangeEnd w:id="${n}"/><w:r><w:commentReference w:id="${n}"/></w:r>`
export function docx(paras, comments = 0) {
  const z = new AdmZip(), add = (n, s) => z.addFile(n, Buffer.from('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>' + s))
  const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', PK = 'http://schemas.openxmlformats.org/package/2006', OD = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships', WM = 'application/vnd.openxmlformats-officedocument.wordprocessingml'
  add('[Content_Types].xml', `<Types xmlns="${PK}/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="${WM}.document.main+xml"/><Override PartName="/word/comments.xml" ContentType="${WM}.comments+xml"/></Types>`)
  add('_rels/.rels', `<Relationships xmlns="${PK}/relationships"><Relationship Id="r1" Type="${OD}/officeDocument" Target="word/document.xml"/></Relationships>`)
  add('word/_rels/document.xml.rels', `<Relationships xmlns="${PK}/relationships"><Relationship Id="r1" Type="${OD}/comments" Target="comments.xml"/></Relationships>`)
  add('word/document.xml', `<w:document ${W}><w:body>${paras.join('')}<w:sectPr/></w:body></w:document>`)
  add('word/comments.xml', `<w:comments ${W}>${Array.from({ length: comments }, (_, n) => `<w:comment w:id="${n}" ${D} w:initials="S"><w:p>${run('批注' + n)}</w:p></w:comment>`).join('')}</w:comments>`)
  return Array.from(z.toBuffer())
}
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
export const readFile = read
export const plain = (paras) => paras.map((p) => p.replace(/\{del:[^|]*\|[^}]*\}/g, '').replace(/\{ins:[^|]*\||\}|\[\d|\d\]|\*\d|•/g, ''))

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
// commands sent in one go, none waiting for the answer to the one before
export const together = (list) => page.evaluate((l) => Promise.all(l.map(([a, p]) => window.__loExecutor.executeCommand(a, p || {}).catch((e) => ({ success: false, message: String(e) })))), list)
let failures = 0, ran = 0, page = null, current = ''
export const check = (label, ok, detail = '') => { console.log(`${ok ? 'PASS' : 'FAIL'}  ${current}: ${label}${!ok && detail ? '  — ' + detail : ''}`); if (!ok) failures++ }
export const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)
export const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(`${a} ${JSON.stringify(r).slice(0, 200)}`); return r }
export const select = (a, ao, b = a, bo = ao) => ok('debug_mur_select', { a, ao, b, bo })
export const load = async (bytes, view, track = true) => { await ok('load_document', { name: 'review.docx', bytes }); await ok('set_track_changes', { on: track }); await ok('set_revision_view', { mode: view }) }
let files = 0
export const saved = async (step) => {
  const { bytes } = await ok('export_document', { name: 'saved.docx' })
  if (process.env.OUT) { const dir = path.join(process.env.OUT, current.replace(/[^\p{L}\p{N}]+/gu, '-')); fs.mkdirSync(dir, { recursive: true }); fs.writeFileSync(path.join(dir, `${++files}-${step}.docx`), Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes))) }
  return read(bytes)
}
export const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
export const diff = (want, got) => { const i = [...Array(Math.max(want.length, got.length)).keys()].find((k) => want[k] !== got[k]); return `paragraph ${i}: want ${want[i]} got ${got[i]}` }
export const keys = async (list) => { await page.bringToFront(); await page.focus('[data-lo-ime]'); for (const k of list) await page.keyboard.press(k); await new Promise((r) => setTimeout(r, 600)); await ok('get_doc_kind') }
// edit, then undo to the original file and redo to the edited one; returns the edited file
export async function roundTrip(edit, steps = 1) {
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
export async function scenario(name, fn) {
  if (process.env.ONLY && !new RegExp(process.env.ONLY).test(name)) return
  current = name; ran++
  try { if (!page) page = await openEditor(browser); await fn() } catch (e) {
    check('the editor answers to the end', false, String(e.message).slice(0, 200))
    if (page) await Promise.race([page.close().catch(() => {}), new Promise((r) => setTimeout(r, 5000))])   // a hung engine takes its page with it
    page = null
  }
}
export async function finish() {
  await Promise.race([browser.close(), new Promise((r) => setTimeout(r, 5000))]); server.close()
  if (!ran) { console.log('no case ran'); failures++ }
  console.log(failures ? `\n${failures} FAILED` : `\nall passed (${ran} cases)`)
  process.exit(failures ? 1 : 0)
}
