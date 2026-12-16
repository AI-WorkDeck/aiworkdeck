#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2357）：Word 文档第一次保存前后字号、字体与分页不变。
// 新建文档按界面语言：中文界面 10.5 磅，其他语言 11 磅，写进文件自己的样式。
// 没有样式部件的外来 docx 按正文定：以中文为主用中文 Windows Word 的 11 磅等线、段后 8 磅、1.16 倍（owner 12-16，dev-board#2375），否则用英文版 Microsoft 365 Word 的
// 12 磅 Aptos、段后 8 磅、1.16 倍行距；打开时就是这个字号。两种界面语言都跑一遍。
// 有 docDefaults 没有 pPrDefault 的外来 docx 只补段落缺省（同一个按正文定的口径）；存盘只写回原文件写过的缺省；文件没写中文/复杂文种字体时
// 存盘把引擎的占位字体（OpenSymbol 等）写成空名，打开时屏幕字体不变（dev-board#2375）。
//
// Run:  npm run test:lowa-default-font-size   (from frontend/)
//       NEW_DOC_TEMPLATE_DIR=<dir> 可指向旧模板做负对照。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { loadWorkerFunctions } from '../lowa-unit/_workerFns.mjs'

const templates = process.env.NEW_DOC_TEMPLATE_DIR || path.resolve(here, '../../../backend/src/main/resources/new-document')
const PARAS = 60
const ZH = '甲方应在收到货物后七日内完成验收，逾期未验收的视为验收合格，乙方不再承担质量异议期内的任何责任。'
const EN = 'The Buyer shall inspect the goods within seven days of delivery, and goods not inspected in time are accepted.'

async function longDocx(template, { styles, line }) {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.join(templates, template)))
  const body = Array.from({ length: PARAS }, (_, i) => `<w:p><w:r><w:t xml:space="preserve">${i + 1}. ${line}</w:t></w:r></w:p>`).join('')
  const xml = await zip.file('word/document.xml').async('string')
  assert.ok(xml.includes('<w:p/>'), 'the blank template has one empty paragraph')
  zip.file('word/document.xml', xml.replace('<w:p/>', body))
  const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
  const NORMAL = '<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>'
  // 'a'：有样式部件但没有 docDefaults（Word 照样按自己的 Normal 模板显示）；'b'：docDefaults 只有字体没有字号（Word 显示 10 磅，引擎一致，不动）
  // 'e'：docDefaults 是空的（Word 同样按自己的 Normal 模板显示）
  if (styles === 'e') zip.file('word/styles.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles ${W}><w:docDefaults/>${NORMAL}</w:styles>`)
  // 'r'：docDefaults 只有段落缺省（段后 0、单倍），没有 rPrDefault（Word 的字体字号取自己的 Normal 模板）
  if (styles === 'r') zip.file('word/styles.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles ${W}><w:docDefaults><w:pPrDefault><w:pPr><w:spacing w:after="0" w:line="240" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults>${NORMAL}</w:styles>`)
  if (styles === 'a') zip.file('word/styles.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles ${W}>${NORMAL}</w:styles>`)
  if (styles === 'b') zip.file('word/styles.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles ${W}><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Aptos" w:hAnsi="Aptos" w:eastAsia="DengXian" w:cs="Aptos"/></w:rPr></w:rPrDefault></w:docDefaults>${NORMAL}</w:styles>`)
  // 'p'：docDefaults 有字号、有空的 pPrDefault、没写中文字体（Word 用 0 磅单倍，中文字体由 Word 自己挑）
  if (styles === 'p') zip.file('word/styles.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles ${W}><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/><w:sz w:val="21"/><w:szCs w:val="21"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr/></w:pPrDefault></w:docDefaults>${NORMAL}</w:styles>`)
  if (styles === 'a' || styles === 'b' || styles === 'p' || styles === 'e' || styles === 'r') { // 模板没挂样式部件时补上挂接，保证引擎真的读到它
    const rels = await zip.file('word/_rels/document.xml.rels').async('string')
    if (!rels.includes('styles.xml')) zip.file('word/_rels/document.xml.rels', rels.replace('</Relationships>', '<Relationship Id="rIdSt" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>'))
    const ct = await zip.file('[Content_Types].xml').async('string')
    if (!ct.includes('styles.xml')) zip.file('[Content_Types].xml', ct.replace('</Types>', '<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>'))
  }
  if (!styles) {
    zip.remove('word/styles.xml')
    for (const [part, re] of [['[Content_Types].xml', /<Override[^>]*styles\.xml[^>]*\/>/g], ['word/_rels/document.xml.rels', /<Relationship [^>]*styles\.xml[^>]*\/>/g]]) {
      zip.file(part, (await zip.file(part).async('string')).replace(re, ''))
    }
  }
  return zip.generateAsync({ type: 'nodebuffer' })
}

// 每段的中西文字号，以及每页第一段
const DEBUG = `debug_layout() {
  const sizes = new Set(), spacings = new Set(), starts = []; let last = 0, n = 0;
  const vc = ctrl.getViewCursor(), en = xModel.getText().createEnumeration();
  while (en.hasMoreElements()) {
    const p = en.nextElement();
    sizes.add(p.getPropertyValue('CharHeightAsian') + '/' + p.getPropertyValue('CharHeight') + ' ' + p.getPropertyValue('CharFontNameAsian') + '/' + p.getPropertyValue('CharFontName'));
    const ls = p.getPropertyValue('ParaLineSpacing'); spacings.add(p.getPropertyValue('ParaBottomMargin') + ' ' + ls.Mode + ':' + ls.Height);
    vc.gotoRange(p.getStart(), false);
    const page = vc.getPage(); if (page !== last) { starts.push(n); last = page; }
    n++;
  }
  return { success: true, sizes: Array.from(sizes), spacings: Array.from(spacings), starts };
},
// 不改写的导出（引擎原样，即改动前 master 的大小）：临时清掉打开时记下的原文件信息再导出
debug_raw_export() {
  const keep = [statedDocx, standInScriptFonts];
  statedDocx = null; standInScriptFonts = {};
  try { return EXEC.export_document({ name: 'raw.docx' }); } finally { statedDocx = keep[0]; standInScriptFonts = keep[1]; }
},
// 让下一次 load_document 的第一种打开方式（MEMFS 文件）拿到 null，逼它走 private:stream（复核 P2）
debug_force_stream() {
  const real = desktop;
  desktop = { loadComponentFromURL(u, f, s, a) { if (/^file:\\/\\/\\/tmp\\/ai_doc_/.test(String(u))) { desktop = real; return null; } return real.loadComponentFromURL(u, f, s, a); } };
  return { success: true };
},
// 打开后按一次撤销：打开时补的缺省不在撤销栈里，撤销不改任何东西，文档也不变成已修改（dev-board#2375）
debug_undo_once() {
  const um = xModel.getUndoManager(), possible = !!um.isUndoPossible();
  if (possible) um.undo();
  return { success: true, possible, modified: !!xModel.isModified() };
},
// 把文件没写的文种字体设成引擎自己挑的占位字体量一次每页首段，再还原：证明打开后屏幕排版就是引擎原样（不跳）
debug_symbol_starts() {
  const d = xModel.createInstance('com.sun.star.text.Defaults'), keep = {}, engine = {};
  const standIns = typeof standInScriptFonts === 'undefined' ? {} : standInScriptFonts;
  for (const a in standIns) engine[standIns[a][0]] = standIns[a][1];
  for (const k in engine) { keep[k] = d.getPropertyValue(k); d.setPropertyValue(k, engine[k]); }
  const starts = []; let last = 0, n = 0;
  const vc = ctrl.getViewCursor(), en = xModel.getText().createEnumeration();
  while (en.hasMoreElements()) { const p = en.nextElement(); vc.gotoRange(p.getStart(), false); const page = vc.getPage(); if (page !== last) { starts.push(n); last = page; } n++; }
  for (const k in keep) d.setPropertyValue(k, keep[k]);
  return { success: true, starts, engineFonts: engine };
},`

preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') return Buffer.from(bytes.toString().replace('const EXEC = {', 'const EXEC = {\n' + DEBUG))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_layout","debug_symbol_starts","debug_undo_once","debug_raw_export","debug_force_stream"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail) => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + '  — ' + JSON.stringify(detail)); if (!ok) failures++ }
const U = undefined
const CASES = [
  // 存盘只写原文件写过的缺省（dev-board#2375 续）：原文件没写的字号、字体、段距都不写，每种 Word 照旧用自己的缺省。
  // [标签, 模板, 带样式, 正文, 屏幕上的「中文字号/西文字号 中文字体/西文字体」(null = 只比字号), 存盘的 docDefaults/Normal（U = 不写）]
  ['新建（中文界面模板）A4', 'blank-a4-zh.docx', true, ZH, '10.5/10.5', { eastAsia: 'Noto Serif SC', cs: U, after: '0', line: '240', widow: 'off', sz: '21' }],
  ['新建（中文界面模板）Letter', 'blank-letter-zh.docx', true, ZH, '10.5/10.5', { eastAsia: 'Noto Serif SC', cs: U, after: '0', line: '240', widow: 'off', sz: '21' }],
  ['新建（其他语言模板）A4', 'blank-a4.docx', true, EN, '11/11', { eastAsia: 'Noto Serif SC', cs: U, after: '0', line: '240', widow: 'off', sz: '22' }],
  ['新建（其他语言模板）Letter', 'blank-letter.docx', true, EN, '11/11', { eastAsia: 'Noto Serif SC', cs: U, after: '0', line: '240', widow: 'off', sz: '22' }],
  ['外来无样式·中文正文', 'blank-a4.docx', false, ZH, '11/11 等线/等线', { sz: U, eastAsia: U, cs: U, ascii: U, after: U, line: U }],
  ['外来无样式·英文正文', 'blank-a4.docx', false, EN, '12/12 DengXian/Aptos', { sz: U, eastAsia: U, cs: U, ascii: U, after: U, line: U }],
  ['外来有样式无 docDefaults·中文正文', 'blank-a4.docx', 'a', ZH, '11/11 等线/等线', { sz: U, eastAsia: U, cs: U, ascii: U, after: U, line: U }],
  ['外来有样式无 docDefaults·英文正文', 'blank-a4.docx', 'a', EN, '12/12 DengXian/Aptos', { sz: U, eastAsia: U, cs: U, ascii: U, after: U, line: U }],
  ['外来 docDefaults 为空·英文正文', 'blank-a4.docx', 'e', EN, '12/12 DengXian/Aptos', { sz: U, eastAsia: U, cs: U, ascii: U, after: U, line: U }],
  ['外来 docDefaults 为空·中文正文', 'blank-a4.docx', 'e', ZH, '11/11 等线/等线', { sz: U, eastAsia: U, cs: U, ascii: U, after: U, line: U }],
  ['外来只有段落缺省·英文正文', 'blank-a4.docx', 'r', EN, '12/12 DengXian/Aptos', { sz: U, eastAsia: U, cs: U, ascii: U, after: '0', line: '240' }],
  // 中文正文、写了段落缺省只缺字体字号：保持引擎原样（编辑器里等线单倍比 Word 高，补了反而多一页）。
  // 引擎原样屏幕上中文 10.5、重开后 11——这是改动前就有的，这条不查重开。
  ['外来只有段落缺省·中文正文（不动）', 'blank-a4.docx', 'r', ZH, '10.5/11', { sz: U, ascii: U, after: '0', line: '240' }],
  // 字号照文件（Word 显示 10 磅）；没有 pPrDefault，存盘也不写，Word 照旧用自己的段落缺省
  ['外来 docDefaults 无字号无段落缺省·中文正文', 'blank-a4.docx', 'b', ZH, '10/10', { eastAsia: 'DengXian', cs: 'Aptos', ascii: 'Aptos', sz: U, after: U, line: U }],
  ['外来 docDefaults 无字号无段落缺省·英文正文', 'blank-a4.docx', 'b', EN, '10/10', { eastAsia: 'DengXian', cs: 'Aptos', ascii: 'Aptos', sz: U, after: U, line: U }],
  // 有空的 pPrDefault（Word 用 0 磅单倍）；没写中文字体：存盘也不写
  ['外来有段落缺省、没写中文字体', 'blank-a4.docx', 'p', ZH, '10.5/10.5', { sz: '21', ascii: 'Calibri', eastAsia: U, cs: U, after: U, normalEastAsia: U }],
]
// 原文件写过的属性（docDefaults 与 Normal 合在一起），只比字体、字号、段距这几类
const { statedDefaults } = loadWorkerFunctions(['xmlChildAttrs', 'xmlInner', 'defaultParaStyleBlock', 'statedDefaults'])
const COMPARED = ['rFonts', 'sz', 'szCs', 'kern', 'lang', 'color', 'spacing', 'widowControl', 'suppressAutoHyphens']
function unstatedIn(saved, orig) {
  const all = s => { const o = {}; for (const m of [s.rPr, s.normalR, s.pPr, s.normalP]) for (const k in (m || {})) o[k] = (o[k] || []).concat(m[k]); return o }
  const a = all(saved), b = all(orig), extra = []
  for (const tag of COMPARED) for (const at of (a[tag] || [])) if (!(b[tag] || []).includes(at)) extra.push(tag + '@' + at)
  for (const tag of COMPARED) if (a[tag] && !b[tag]) extra.push(tag)
  return Array.from(new Set(extra))
}
// 中央目录里每个部件的压缩方法
function zipMethods(u8) {
  const dv = new DataView(u8.buffer, u8.byteOffset, u8.byteLength)
  let eocd = u8.length - 22
  while (dv.getUint32(eocd, true) !== 0x06054b50) eocd--
  const out = {}
  for (let i = 0, p = dv.getUint32(eocd + 16, true); i < dv.getUint16(eocd + 10, true); i++) {
    const n = dv.getUint16(p + 28, true)
    out[Buffer.from(u8.subarray(p + 46, p + 46 + n)).toString()] = dv.getUint16(p + 10, true)
    p += 46 + n + dv.getUint16(p + 30, true) + dv.getUint16(p + 32, true)
  }
  return out
}
// 屏幕上的段后与行距（段后 1/100 毫米、行距 模式:值；0:116 = 按比例 1.16 倍）。没有缺省的文件照 Word 显示：
// 中文正文按中文 Windows Word（owner 12-16 决定，dev-board#2375），英文正文按英文 Word，都是段后 8 磅、1.16 倍；
// 文件自己写了段距的照文件。没列的不查。
const SCREEN_SPACING = {
  '外来无样式·中文正文': '282 0:116', '外来无样式·英文正文': '282 0:116',
  '外来有样式无 docDefaults·中文正文': '282 0:116', '外来有样式无 docDefaults·英文正文': '282 0:116',
  '外来 docDefaults 为空·中文正文': '282 0:116', '外来 docDefaults 为空·英文正文': '282 0:116',
  '外来只有段落缺省·中文正文（不动）': '0 0:100', '外来只有段落缺省·英文正文': '0 0:100',
  '外来 docDefaults 无字号无段落缺省·中文正文': '282 0:116', '外来 docDefaults 无字号无段落缺省·英文正文': '282 0:116',
}
const attr = (xml, tag, name) => new RegExp('<w:' + tag + ' [^>]*w:' + name + '="([^"]*)"').exec(xml)?.[1]
try {
  for (const uilang of ['zh-CN', 'en-US']) {
    const page = await openEditor(browser, { clipboard: false, query: 'uilang=' + uilang })
    const ok = async (a, p = {}) => { const r = await page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p); assert.equal(r?.success, true, a + ': ' + JSON.stringify(r)); return r }
    const exportDocx = () => page.evaluate(async () => Array.from((await window.__loExecutor.executeCommand('export_document', { name: 'a.docx' })).bytes))
    for (const [name, template, styles, line, shown, want] of CASES) {
      const label = '[' + uilang + '] ' + name
      const bytes = await longDocx(template, { styles, line })
      await ok('load_document', { name: 'a.docx', bytes: Array.from(bytes), authorName: '测试用户' })
      const before = await ok('debug_layout')
      const seen = before.sizes.map(x => shown.includes(' ') ? x : x.split(' ')[0])
      check(label + '：打开时 ' + shown, seen.length === 1 && seen[0] === shown, before.sizes)
      if (SCREEN_SPACING[name]) check(label + '：屏幕上段后与行距 ' + SCREEN_SPACING[name], before.spacings.length === 1 && before.spacings[0] === SCREEN_SPACING[name], before.spacings)
      const out = await exportDocx()
      const saved = await (await JSZip.loadAsync(Uint8Array.from(out))).file('word/styles.xml').async('string')
      const defaults = /<w:docDefaults>[\s\S]*?<\/w:docDefaults>/.exec(saved)?.[0] || ''
      const normal = /<w:style [^>]*w:styleId="Normal"[\s\S]*?<\/w:style>/.exec(saved)?.[0] || ''
      const spacing = (k) => attr(normal, 'spacing', k) ?? attr(defaults, 'spacing', k) // 段距以 Normal 为准，没有再看缺省
      const got = { sz: attr(defaults, 'sz', 'val'), eastAsia: attr(defaults, 'rFonts', 'eastAsia'), cs: attr(defaults, 'rFonts', 'cs'), ascii: attr(defaults, 'rFonts', 'ascii'), after: spacing('after'), line: spacing('line'), widow: /<w:widowControl\/>/.test(normal) ? 'on' : 'off', normalEastAsia: attr(normal, 'rFonts', 'eastAsia') }
      check(label + '：存盘的缺省（段距取 Normal）' + JSON.stringify(want, (k, v) => v === undefined ? '-' : v), Object.keys(want).every(k => got[k] === want[k]), got)
      // 通则：存盘的 docDefaults 与 Normal 里，字体、字号、段距这几类属性只出现原文件写过的；原文件没有主题部件就不带
      const original = await JSZip.loadAsync(bytes), savedZip = await JSZip.loadAsync(Uint8Array.from(out))
      const origStyles = original.file('word/styles.xml') ? await original.file('word/styles.xml').async('string') : null
      const extra = unstatedIn(statedDefaults(saved), statedDefaults(origStyles))
      check(label + '：存盘不多写原文件没写的缺省', extra.length === 0, extra)
      // 自动断字的实际效果（复核 H1）：settings 开了 autoHyphenation，且缺省与 Normal 都没写 suppressAutoHyphens 才断字。
      // 原文件不断字，存盘后也不能断字
      const hyphenates = async (z) => {
        const st = z.file('word/settings.xml') ? await z.file('word/settings.xml').async('string') : ''
        const sy = z.file('word/styles.xml') ? await z.file('word/styles.xml').async('string') : ''
        const on = /<w:autoHyphenation(?:\s+w:val="(?:true|1|on)")?\s*\/>/.test(st)
        const dd = /<w:docDefaults>[\s\S]*?<\/w:docDefaults>/.exec(sy)?.[0] || '', nm = /<w:style [^>]*w:styleId="Normal"[\s\S]*?<\/w:style>/.exec(sy)?.[0] || ''
        const suppressed = /<w:suppressAutoHyphens(?:\s+w:val="(?:true|1|on)")?\s*\/>/.test(dd + nm)
        return on && !suppressed
      }
      const hyphBefore = await hyphenates(original), hyphAfter = await hyphenates(savedZip)
      check(label + '：自动断字与原文件一致', hyphBefore === hyphAfter, { original: hyphBefore, saved: hyphAfter })
      const theme = n => Object.keys(n.files).filter(f => /^word\/theme\//.test(f))
      check(label + '：主题部件与原文件一致', JSON.stringify(theme(savedZip)) === JSON.stringify(theme(original)), { saved: theme(savedZip), original: theme(original) })
      const undo = await ok('debug_undo_once')
      const afterUndo = await ok('debug_layout')
      check(label + '：打开后撤销一次，什么都不变、不算修改', !undo.possible && !undo.modified && JSON.stringify([afterUndo.sizes, afterUndo.starts]) === JSON.stringify([before.sizes, before.starts]), { undo, before, afterUndo })
      const sym = await ok('debug_symbol_starts')
      check(label + '：屏幕排版与引擎原缺省字体一致（不跳）', JSON.stringify(sym.starts) === JSON.stringify(before.starts), { starts: before.starts, withSymbol: sym.starts })
      await ok('load_document', { name: 'a.docx', bytes: out, authorName: '测试用户' })
      const after = await ok('debug_layout')
      const undo2 = await ok('debug_undo_once')
      check(label + '：重开后撤销一次，什么都不变、不算修改', !undo2.possible && !undo2.modified, undo2)
      if (!name.includes('（不动）')) check(label + '：重开后字号、字体与每页首段不变（多页）', before.starts.length > 1 && JSON.stringify([after.sizes, after.starts]) === JSON.stringify([before.sizes, before.starts]), { before, after })
    }
    // Word 写的真文件（template-sample）：改写的部件压缩存放（方法 8），存出来不比引擎原样大 20% 以上（复核 S1）
    // 中文无缺省文件：打开后改一个字再存，存盘仍不多写原文件没写的缺省，也不带主题（屏幕上的中文 Windows Word 样子只在屏幕上）。
    // 几条打开路径都要守住（复核 P1/P2）：只换修订署名的 load_document、换文档被引擎拒收，都不能丢掉打开时记下的原文件；
    // 第一种打开方式失败、走 private:stream 打开的，同样要记下原文件。
    // 截掉一半的 docx：引擎两条打开路径都拒收（同 load-rejected.mjs 的 truncated）
    const rejected = (bytes) => Array.from(bytes.subarray(0, Math.floor(bytes.length / 2)))
    // 三条附加路径与界面语言无关，只在中文界面跑一遍（这个 CI 作业贴着 25 分钟上限）
    for (const route of uilang === 'zh-CN' ? ['打开', '换署名', '换文档被拒', 'stream 打开'] : ['打开']) for (const styles of [false, 'a', 'e']) {
      const label = '[' + uilang + '] 中文无缺省（' + (styles || '无样式') + '，' + route + '）改一个字再存'
      const bytes = await longDocx('blank-a4.docx', { styles, line: ZH })
      if (route === 'stream 打开') await ok('debug_force_stream')
      const opened = await ok('load_document', { name: 'a.docx', bytes: Array.from(bytes), authorName: '测试用户' })
      if (route === 'stream 打开') check(label + '：确实走 stream', opened.via === 'stream', opened.via)
      if (route === '换署名') await ok('load_document', { authorName: '另一位用户' })
      if (route === '换文档被拒') {
        const r = await page.evaluate((b) => window.__loExecutor.executeCommand('load_document', { name: 'b.docx', bytes: b, authorName: '测试用户' }).then(x => ({ success: x.success, code: x.code })), rejected(bytes))
        check(label + '：坏文件被拒', r.success === false && r.code === 'DOC_REJECTED', r)
      }
      const shownNow = await ok('debug_layout')
      await ok('insert_at_cursor', { text: '改' })
      const out = await exportDocx()
      const savedZip = await JSZip.loadAsync(Uint8Array.from(out)), original = await JSZip.loadAsync(bytes)
      const saved = await savedZip.file('word/styles.xml').async('string')
      const origStyles = original.file('word/styles.xml') ? await original.file('word/styles.xml').async('string') : null
      const extra = unstatedIn(statedDefaults(saved), statedDefaults(origStyles))
      const themes = Object.keys(savedZip.files).filter(f => /^word\/theme\//.test(f))
      check(label + '：不写原文件没写的缺省', extra.length === 0 && themes.length === 0 && !/<w:sz w:val="22"|w:after="160"|w:line="278"/.test(saved), { extra, themes, shown: shownNow.sizes, spacings: shownNow.spacings })
    }
    if (uilang === 'zh-CN') {
      const sample = fs.readFileSync(path.resolve(here, '../../../backend/src/test/resources/fixtures/template-sample.docx'))
      await ok('load_document', { name: 'a.docx', bytes: Array.from(sample), authorName: '测试用户' })
      const raw = (await ok('debug_raw_export')).bytes
      const out = Uint8Array.from(await exportDocx())
      const m = zipMethods(out)
      const rewritten = ['word/styles.xml', 'word/theme/theme1.xml'].filter(n => n in m)
      check('template-sample：改写的部件压缩存放（方法 8）', rewritten.length > 0 && rewritten.every(n => m[n] === 8), m)
      const rawLen = Object.keys(raw).length
      check('template-sample：存盘大小不超过引擎原样的 1.2 倍', out.length <= rawLen * 1.2, { saved: out.length, raw: rawLen })
      const back = await JSZip.loadAsync(out, { checkCRC32: true })
      check('template-sample：压缩包完好（CRC 校验）', !!back.file('word/document.xml'), Object.keys(back.files).length)
    }
    await page.close()
  }
} finally { await browser.close(); server.close() }
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
