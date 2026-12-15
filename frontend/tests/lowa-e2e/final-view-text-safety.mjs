#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2237, real engine: an edit in the Final view writes exactly the text the lawyer sees, whatever another
// lawyer deleted inside it. [x] = deleted by 审阅人, hidden in Final. Review of PR #2320:
//  1. 合同价款为10[0]0元整: 合同价款为108 pasted over 合同价款为100 gave 合同价款为1080元整;
//  2. a table cell 10[0]0: 1000 pasted over 100 reported success and changed nothing;
//  3. replace all / replace one / delete a match / rewrite a paragraph, then undo, with a deletion earlier in the line;
//  4. a save in the middle of a replace-all of more than 50 hits;
//  5. an edit on both sides of a field: all of it or nothing.
// Also: footnotes, backward selections, several edits in a row, AI edits, tracking off.
// Every row is judged on the saved docx: the final text is the expected one, "reject all" gives the original words, no
// deletion of 审阅人 is lost, one undo per edit gives the original file, redo gives the edited one.
//
// Run:  npm run test:lowa-final-view-text-safety   (from frontend/). ONLY=<regex> picks rows; S_WORKER=<office_thread.js>.
import { createRequire } from 'node:module'
import fs from 'node:fs'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const AdmZip = createRequire(import.meta.url)('adm-zip')

const DEBUG = String.raw`
  debug_fvts_select(p) {   // p.at / p.to: [text, 'start'|'end'] of a search hit; p.cell: a whole cell; p.note: the whole first footnote
    const vc = ctrl.getViewCursor(), point = function (w) {
      const sd = xModel.createSearchDescriptor(); sd.setSearchString(w[0]); const h = xModel.findFirst(sd);
      if (!h) throw new Error('not found: ' + w[0]);
      return w[1] === 'end' ? h.getEnd() : h.getStart();
    };
    let a, b;
    if (p.cell || p.note) {
      const t = p.cell ? xModel.getTextTables().getByIndex(0).getCellByName(p.cell) : xModel.getFootnotes().getByIndex(0);
      a = t.getStart(); b = t.getEnd();
    } else { a = point(p.at); b = p.to ? point(p.to) : null; }
    if (p.backward) { const t = a; a = b; b = t; }
    if (p.mouse) {   // the controller's selection, as a mouse drag makes it (inside a cell the view cursor then reads '')
      const c = a.getText().createTextCursorByRange(a); c.gotoRange(b, true); ctrl.select(c)
    } else { vc.gotoRange(a, false); if (b) vc.gotoRange(b, true); }
    return { success: true, view: String(vc.getString()), selection: String(ctrl.getSelection().getByIndex(0).getString()) };
  },
`
const WORKER = process.env.S_WORKER ? fs.readFileSync(process.env.S_WORKER) : null
function patchServed(u, c) {
  if (u === '/office_thread.js') return Buffer.from((WORKER || c).toString('utf8').replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  if (/^\/assets\/editor-.*\.js$/.test(u)) return Buffer.from(c.toString('utf8').replace(/(['"])get_hyperlink_at_cursor\1/, '$&,"debug_fvts_select"'), 'utf8')
  return c
}

// ---- fixture: text in [..] is deleted by 审阅人; {F} a field showing 2026; {N} the footnote reference ----
const OTHER = '审阅人'
const LINES = {
  price: '合同价款为10[0]0元整。', days: '前[删除]言：甲方应于[五]三日内付款，乙方应于三日内交货。', sign: '本合同于{F}年签[订]署，一式两份。',
  note: '争议解决{N}见附注。', plain: '[原]第一[旧]条双方协商一致。', off: '违约金[壹]拾万元，逾期加倍。', last: '本页以下无正文。',
}
const NOTE = '脚注金额10[0]0元。', CELLS = ['10[0]0', '服[甲]务协议']
let ids = 100
const run = (t, tag = 't') => `<w:r><w:${tag} xml:space="preserve">${t}</w:${tag}></w:r>`
const inline = (s) => s.split(/(\[[^\]]*\]|\{F\}|\{N\})/).filter(Boolean).map((t) => t === '{F}' ? `<w:fldSimple w:instr=" DOCPROPERTY Jahr ">${run('2026')}</w:fldSimple>`
  : t === '{N}' ? '<w:r><w:rPr><w:vertAlign w:val="superscript"/></w:rPr><w:footnoteReference w:id="2"/></w:r>'
    : t[0] === '[' ? `<w:del w:id="${ids++}" w:author="${OTHER}" w:date="2026-12-01T00:00:00Z">${run(t.slice(1, -1), 'delText')}</w:del>` : run(t)).join('')
const para = (s) => `<w:p>${inline(s)}</w:p>`
const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', HEAD = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
function docx(body) {
  const zip = new AdmZip(), add = (n, s) => zip.addFile(n, Buffer.from(HEAD + s, 'utf8'))
  const REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships', CT = 'application/vnd.openxmlformats-officedocument.wordprocessingml.'
  add('[Content_Types].xml', `<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="${CT}document.main+xml"/><Override PartName="/word/footnotes.xml" ContentType="${CT}footnotes+xml"/></Types>`)
  add('_rels/.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${REL}/officeDocument" Target="word/document.xml"/></Relationships>`)
  add('word/_rels/document.xml.rels', `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${REL}/footnotes" Target="footnotes.xml"/></Relationships>`)
  add('word/footnotes.xml', `<w:footnotes ${W}><w:footnote w:type="separator" w:id="0"><w:p><w:r><w:separator/></w:r></w:p></w:footnote><w:footnote w:type="continuationSeparator" w:id="1"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:footnote><w:footnote w:id="2">${para(NOTE)}</w:footnote></w:footnotes>`)
  add('word/document.xml', `<w:document ${W}><w:body>${body}</w:body></w:document>`)
  return Array.from(zip.toBuffer())
}
const table = `<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid><w:tr>${CELLS.map((c) => `<w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr>${para(c)}</w:tc>`).join('')}</w:tr></w:tbl>`
const L = LINES, MAIN = docx([L.price, L.days, L.sign, L.note, L.plain, L.off].map(para).join('') + table + para(L.last))
// round 2 of the review: a shown paragraph break or field between the caret and the next shown character
const KEYS = docx(['甲方负责[旧]', '乙方承担。', '丁方签字。', '[前]丙方负责。', '签订于{F}[年]日。'].map(para).join(''))
const MANY = docx(Array.from({ length: 120 }, (_, i) => para(`第${i + 1}[旧]条：甲方应付款[项]，逾期甲方加倍。`)).join(''))

// ---- the saved file: per paragraph, runs [kind:author, text] (a field result is live text) ----
function saved(bytes) {
  const zip = new AdmZip(Buffer.from(Array.isArray(bytes) ? bytes : Object.values(bytes)))
  const read = (xml) => (xml.match(/<w:p[ >][\s\S]*?<\/w:p>/g) || []).map((p) => {
    const out = [], body = p.replace(/<w:pPr>[\s\S]*?<\/w:pPr>/, ''), text = (s, tag) => [...s.matchAll(new RegExp(`<w:${tag}(?: [^>]*)?>([^<]*)`, 'g'))].map((m) => m[1]).join('')
    const push = (k, t) => { if (!t) return; const l = out[out.length - 1]; if (l && l[0] === k) l[1] += t; else out.push([k, t]) }
    for (const m of body.matchAll(/<w:(ins|del) [^>]*w:author="([^"]*)"[^>]*>([\s\S]*?)<\/w:\1>|<w:r[ >][\s\S]*?<\/w:r>/g)) m[1] ? push(`${m[1]}:${m[2]}`, text(m[3], 'delText') || text(m[3], 't')) : push('live', text(m[0], 't'))
    // a tracked deletion of the paragraph mark (w:pPr/w:rPr/w:del): in the final text this paragraph runs into the next
    const mark = (p.match(/<w:pPr>[\s\S]*?<\/w:pPr>/) || [''])[0].match(/<w:rPr>[\s\S]*?<w:(ins|del) [^>]*w:author="([^"]*)"/)
    if (mark) out.push([`${mark[1]}-mark:${mark[2]}`, '¶'])
    return out
  })
  const notes = zip.getEntry('word/footnotes.xml') ? read(zip.readAsText('word/footnotes.xml')).filter((p) => p.length) : []
  const paras = read(zip.readAsText('word/document.xml')).concat(notes)
  const pick = (keep, gone) => paras.map((p) => p.filter(([k]) => keep(k) && !k.includes('-mark:')).map(([, t]) => t).join('') + (p.some(([k]) => k.startsWith(gone + '-mark:')) ? '' : '\n')).join('').replace(/\n$/, '')
  return { json: JSON.stringify(paras), paras, final: pick((k) => !k.startsWith('del'), 'del'), reject: pick((k) => !k.startsWith('ins'), 'ins'), others: paras.flat().filter(([k]) => k === 'del:' + OTHER).map(([, t]) => t).join('|') }
}
const shown = (s) => s.replace(/\[[^\]]*\]/g, '')
const diff = (a, b) => { const x = a.split('\n'), y = b.split('\n'); for (let i = 0; i < Math.max(x.length, y.length); i++) if (x[i] !== y[i]) return `line ${i}: want ${JSON.stringify(x[i])}, got ${JSON.stringify(y[i])}`; return '' }

const PASTE = (t) => (h) => h.ok('replace_selection', { text: t, clipboard: true }), TYPE = (t) => (h) => h.ok('insert_at_cursor', { text: t, replaceSelection: true })
const BACK = (h) => h.ok('delete_backward', {}), DEL = (h) => h.ok('delete_forward', {})
const PRICE = { at: ['合同价款为10', 'start'], to: ['元整', 'start'] }, ai = { __agent: true }
// [name, selection, edit, [shown text, expected text] pairs, options]
const ROWS = [
  ['1 paste 合同价款为108 over 合同价款为100', PRICE, PASTE('合同价款为108'), [['合同价款为100元整', '合同价款为108元整']]],
  ['1 type 合同价款为108 over it', PRICE, TYPE('合同价款为108'), [['合同价款为100元整', '合同价款为108元整']]],
  ['1 backward selection, paste 合同价款为108', { ...PRICE, backward: true }, PASTE('合同价款为108'), [['合同价款为100元整', '合同价款为108元整']]],
  ['1 backward selection, Backspace', { ...PRICE, backward: true }, BACK, [['合同价款为100元整', '元整']]],
  ['2 table cell 10[0]0: paste 1000', { cell: 'A1' }, PASTE('1000'), [['\n100\n', '\n1000\n']]],
  ['2 table cell 10[0]0: paste 108', { cell: 'A1' }, PASTE('108'), [['\n100\n', '\n108\n']]],
  ['2 table cell 10[0]0 selected by mouse: paste 1000', { cell: 'A1', mouse: true }, PASTE('1000'), [['\n100\n', '\n1000\n']]],
  ['2 table cell 10[0]0 selected by mouse: paste 108', { cell: 'A1', mouse: true }, PASTE('108'), [['\n100\n', '\n108\n']]],
  ['2 table cell 服[甲]务协议 selected by mouse: paste 服甲务协议', { cell: 'B1', mouse: true }, PASTE('服甲务协议'), [['服务协议', '服甲务协议']]],
  ['2 table cell 10[0]0 selected by mouse: type 1000', { cell: 'A1', mouse: true }, TYPE('1000'), [['\n100\n', '\n1000\n']]],
  ['2 table cell 10[0]0 selected by mouse: Backspace', { cell: 'A1', mouse: true }, BACK, [['\n100\n', '\n\n']]],
  ['2 table cell 服[甲]务协议: paste 服甲务协议', { cell: 'B1' }, PASTE('服甲务协议'), [['服务协议', '服甲务协议']]],
  ['2 table cell: Backspace over 100', { cell: 'A1' }, BACK, [['\n100\n', '\n\n']]],
  ['2 footnote 脚注金额10[0]0元。: paste 脚注金额108元。', { note: true }, PASTE('脚注金额108元。'), [['脚注金额100元', '脚注金额108元']]],
  ['2 footnote: Backspace over it', { note: true }, BACK, [['脚注金额100元。', '']]],
  ['3 replace all 三日 -> 五日', null, (h) => h.ok('find_replace', { findText: '三日', replaceText: '五日', replaceAll: true }), [['三日', '五日'], ['三日', '五日']]],
  ['3 replace all 一致 -> 同意', null, (h) => h.ok('find_replace', { findText: '第一条双方', replaceText: '第一款各方', replaceAll: true }), [['第一条双方', '第一款各方']]],
  ['3 replace the second 三日', null, (h) => h.ok('replace_nth_match', { findText: '三日', replaceText: '五日', matchIndex: 1 }), [['应于三日内交货', '应于五日内交货']]],
  ['3 delete the second 三日', null, (h) => h.ok('delete_match', { findText: '三日', matchIndex: 1 }), [['应于三日内交货', '应于内交货']]],
  ['3 delete 第一条双方', null, (h) => h.ok('delete_text', { text: '第一条双方' }), [['第一条双方', '']]],
  ['3 rewrite the second paragraph', null, (h) => h.ok('modify_paragraph', { index: 1, newText: '前言：甲方应于五日内付款，丙方应于三日内交货。' }), [['甲方应于三日', '甲方应于五日'], ['乙方', '丙方']]],
  ['3 AI replaces 合同价款为100', null, async (h) => { const r = await h.ok('find_text_locations', { keyword: '合同价款为100', ...ai }); return h.ok('replace_at_position', { anchor: r.matches[0].anchorId, newText: '合同价款为108', ...ai }) }, [['合同价款为100', '合同价款为108']], { views: ['final', 'all'] }],
  ['3 AI replace all 三日 -> 五日', null, (h) => h.ok('find_replace', { findText: '三日', replaceText: '五日', replaceAll: true, ...ai }), [['三日', '五日'], ['三日', '五日']], { views: ['final', 'all'] }],
  ['5 both sides of a field', { at: ['本合同于', 'start'], to: ['，一式', 'start'] }, PASTE('本协议于2026年签字'), [['本合同于2026年签署', '本协议于2026年签字']]],
  ['5 an edit inside the field', { at: ['本合同于', 'start'], to: ['，一式', 'start'] }, PASTE('本协议于2027年签字'), [['本合同于2026年签署', '本协议于2027年签字']]],
  ['three edits in a row', PRICE, async (h) => { await PASTE('合同价款为108')(h); await h.ok('debug_fvts_select', { at: ['乙方', 'start'], to: ['乙方', 'end'] }); await TYPE('丙方')(h); await h.ok('debug_fvts_select', { at: ['加倍', 'start'], to: ['加倍', 'end'] }); return BACK(h) },
    [['合同价款为100元整', '合同价款为108元整'], ['乙方', '丙方'], ['加倍', '']], { edits: 3 }],
  // tracking off: the lawyer's own edit is final, the other lawyer's deletion beside it is not theirs to erase
  ['tracked: Backspace after [壹]', { at: ['拾万元', 'start'] }, BACK, [['违约金拾', '违约拾']]],
  ['tracked: Delete before [壹]', { at: ['违约金', 'end'] }, DEL, [['金拾万', '金万']]],
  ['off: Backspace after [壹]', { at: ['拾万元', 'start'] }, BACK, [['违约金拾', '违约拾']], { off: true }],
  ['off: Delete before [壹]', { at: ['违约金', 'end'] }, DEL, [['金拾万', '金万']], { off: true }],
  ['off: Backspace over 金[壹]拾', { at: ['违约', 'end'], to: ['万元，逾', 'start'] }, BACK, [['违约金拾万', '违约万']], { off: true }],
  ['off: type 贰拾 over 金[壹]拾', { at: ['违约', 'end'], to: ['万元，逾', 'start'] }, TYPE('金贰拾'), [['违约金拾', '违约金贰拾']], { off: true }],
  ['off: table cell 10[0]0 selected by mouse: paste 108', { cell: 'A1', mouse: true }, PASTE('108'), [['\n100\n', '\n108\n']], { off: true }],
  ['off: paste 违约金贰拾 over 违约金拾', { at: ['违约金', 'start'], to: ['万元，逾', 'start'] }, PASTE('违约金贰拾'), [['违约金拾', '违约金贰拾']], { off: true }],
  ['off: Delete at the shown end of 甲方负责[旧] joins the next paragraph', { at: ['甲方负责', 'end'] }, DEL, [['甲方负责\n乙方', '甲方负责乙方']], { off: true, doc: KEYS }],
  ['off: Backspace at the shown start of [前]丙方 joins the previous paragraph', { at: ['丙方负责', 'start'] }, BACK, [['丁方签字。\n丙方', '丁方签字。丙方']], { off: true, doc: KEYS }],
  ['off: Backspace after {field}[年] removes the field', { at: ['日。', 'start'] }, BACK, [['签订于2026日', '签订于日']], { off: true, doc: KEYS }],
  ['tracked: Delete at the shown end of 甲方负责[旧] joins the next paragraph', { at: ['甲方负责', 'end'] }, DEL, [['甲方负责\n乙方', '甲方负责乙方']], { doc: KEYS }],
  ['tracked: Backspace at the shown start of [前]丙方 joins the previous paragraph', { at: ['丙方负责', 'start'] }, BACK, [['丁方签字。\n丙方', '丁方签字。丙方']], { doc: KEYS }],
  ['tracked: Backspace after {field}[年] removes the field', { at: ['日。', 'start'] }, BACK, [['签订于2026日', '签订于日']], { doc: KEYS }],
]

preflight()
const server = await startServer({ patchServed })
const browser = await launchBrowser(await loadPuppeteer())
const only = process.env.ONLY ? new RegExp(process.env.ONLY) : null
let failures = 0, page = null
const open = async () => { if (page) await page.close().catch(() => {}); page = await openEditor(browser) }
const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
const ok = async (a, p) => { const r = await exec(a, p); if (!r || r.success === false) throw new Error(`${a}: ${JSON.stringify(r)}`.slice(0, 300)); return r }
const file = async () => saved((await ok('export_document', { name: 'saved.docx' })).bytes)
const load = async (bytes, view, off) => {
  const r = await exec('load_document', { name: 'a.docx', bytes })
  if (!r || r.kind !== 'writer') throw new Error('load ' + JSON.stringify(r))
  await ok('set_track_changes', { on: !off })
  await ok('set_revision_view', { mode: view })
}
try {
  await open()
  for (const [name, sel, edit, pairs, opt = {}] of ROWS) for (const view of opt.views || ['final']) {
    const label = `${view}: ${name}`
    if (only && !only.test(label)) continue
    const bad = []
    try {
      await load(opt.doc || MAIN, view, opt.off)
      const before = await file()
      const want = pairs.reduce((s, [a, b]) => { if (!s.includes(a)) throw new Error('fixture lacks ' + a); return s.replace(a, b) }, before.final)
      if (sel) await ok('debug_fvts_select', sel)
      let r = null
      try { r = await edit({ ok }) } catch (e) { bad.push('reported a failure: ' + e.message.slice(0, 160)) }
      const after = await file()
      if (r && after.final !== want) bad.push('final text ' + diff(want, after.final))
      if (!r && after.json !== before.json) bad.push('a failed edit changed the file: ' + diff(before.final, after.final))
      if (!opt.off && after.reject !== before.reject) bad.push('reject all ' + diff(before.reject, after.reject))
      if (after.others !== before.others) bad.push(`deletions of the other lawyer: ${before.others} -> ${after.others}`)
      if (r) {
        const n = opt.edits || 1
        for (let i = 0; i < n; i++) await ok('undo')
        const undone = await file()
        if (undone.json !== before.json) bad.push(`after ${n} undo ` + (diff(before.json.replace(/\],\[\[/g, '],\n[['), undone.json.replace(/\],\[\[/g, '],\n[['))))
        for (let i = 0; i < n; i++) await ok('redo')
        const redone = await file()
        if (redone.json !== after.json) bad.push('after redo ' + (diff(after.json.replace(/\],\[\[/g, '],\n[['), redone.json.replace(/\],\[\[/g, '],\n[['))))
      }
    } catch (e) { bad.push(String(e.message).slice(0, 200)); if (/TIMEOUT|timed out|Protocol|detached|DOC_REJECTED|memory access|unaligned/i.test(String(e.message))) await open() }   // a broken engine: the next row gets a fresh one
    console.log((bad.length ? 'FAIL  ' : 'PASS  ') + label + (bad.length ? '  — ' + bad.join(' ;; ') : ''))
    if (bad.length) failures++
  }
  // 4. An autosave can fall between two batches of a long replace-all: the file it writes holds every deletion.
  const label = '4 a save during a replace-all of 240 hits'
  if (!only || only.test(label)) {
    await load(MANY, 'final')
    const before = await file()
    const { result, files } = await page.evaluate(async () => {
      const ex = window.__loExecutor, files = []
      let done = false
      const job = ex.executeCommand('find_replace', { findText: '甲方', replaceText: '乙方', replaceAll: true }).finally(() => { done = true })
      while (!done) { const r = await ex.executeCommand('export_document', { name: 'mid.docx' }); if (r && r.bytes) files.push(Array.from(Array.isArray(r.bytes) ? r.bytes : Object.values(r.bytes))) }
      return { result: await job, files }
    })
    const mids = files.map(saved), partial = mids.filter((m) => m.final.includes('甲方') && m.final.includes('乙方')).length
    const lost = mids.filter((m) => m.others !== before.others || m.reject !== before.reject)
    const after = await file()
    const good = result.replaced === 240 && !lost.length && after.others === before.others && after.reject === before.reject && after.final === before.final.replaceAll('甲方', '乙方')
    console.log((good ? 'PASS  ' : 'FAIL  ') + `${label}: ${files.length} saves, ${partial} of them in the middle` + (good ? '' : `  — replaced ${result.replaced}, ${lost.length} saves differ: ${lost[0] ? diff(before.reject, lost[0].reject) + ' others ' + lost[0].others.length + '/' + before.others.length : ''}`))
    if (!good) failures++
    await ok('undo')
    for (let i = 0; i < 300 && (await file()).json !== before.json; i++) { const u = await exec('undo'); if (!u || u.success === false) break }
    const undone = (await file()).json === before.json
    console.log((undone ? 'PASS  ' : 'FAIL  ') + '4 undoing that replace-all gives the original file'); if (!undone) failures++
  }
} catch (e) { failures++; console.log('FAIL  the run stopped: ' + String(e.stack || e).slice(0, 400)) } finally { await browser.close(); server.close() }
console.log(failures ? `\n${failures} FAILED` : '\nall passed')
process.exit(failures ? 1 : 0)
