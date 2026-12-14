#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2357）：新建的 Word 文档、以及没有样式部件的外来 docx，第一次保存前后字号与分页不变。
// 病灶：没有 styles.xml 时引擎按中文 10.5 / 西文 11 排版，docx 只存得下一个缺省字号，存盘后中文变 11、分页移动。
//
// Run:  npm run test:lowa-default-font-size   (from frontend/)
//       NEW_DOC_TEMPLATE_DIR=<dir> 可指向旧模板做负对照。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { here, preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const templates = process.env.NEW_DOC_TEMPLATE_DIR || path.resolve(here, '../../../backend/src/main/resources/new-document')
const PARAS = 60
const LINE = '甲方应在收到货物后 7 日内完成验收。The Buyer shall inspect the goods within seven days of delivery, and goods not inspected in time are accepted.'

async function longDocx(template, { styles }) {
  const zip = await JSZip.loadAsync(fs.readFileSync(path.join(templates, template)))
  const body = Array.from({ length: PARAS }, (_, i) => `<w:p><w:r><w:t xml:space="preserve">第${i + 1}条 ${LINE}</w:t></w:r></w:p>`).join('')
  const xml = await zip.file('word/document.xml').async('string')
  assert.ok(xml.includes('<w:p/>'), 'the blank template has one empty paragraph')
  zip.file('word/document.xml', xml.replace('<w:p/>', body))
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
  const sizes = new Set(), starts = []; let last = 0, n = 0;
  const vc = ctrl.getViewCursor(), en = xModel.getText().createEnumeration();
  while (en.hasMoreElements()) {
    const p = en.nextElement();
    sizes.add(p.getPropertyValue('CharHeightAsian') + '/' + p.getPropertyValue('CharHeight'));
    vc.gotoRange(p.getStart(), false);
    const page = vc.getPage(); if (page !== last) { starts.push(n); last = page; }
    n++;
  }
  return { success: true, sizes: Array.from(sizes), starts };
},`

preflight()
const server = await startServer({ patchServed(url, bytes) {
  if (url === '/office_thread.js') return Buffer.from(bytes.toString().replace('const EXEC = {', 'const EXEC = {\n' + DEBUG))
  if (/^\/assets\/editor-.*\.js$/.test(url)) return Buffer.from(bytes.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"debug_layout"'))
  return bytes
} })
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail) => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + '  — ' + JSON.stringify(detail)); if (!ok) failures++ }
try {
  const page = await openEditor(browser, { clipboard: false })
  const ok = async (a, p = {}) => { const r = await page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p); assert.equal(r?.success, true, a + ': ' + JSON.stringify(r)); return r }
  const exportDocx = () => page.evaluate(async () => Array.from((await window.__loExecutor.executeCommand('export_document', { name: 'a.docx' })).bytes))
  for (const [label, template, styles] of [['新建 A4', 'blank-a4.docx', true], ['新建 Letter', 'blank-letter.docx', true], ['外来无样式', 'blank-a4.docx', false]]) {
    const bytes = await longDocx(template, { styles })
    await ok('load_document', { name: 'a.docx', bytes: Array.from(bytes), authorName: '测试用户' })
    const before = await ok('debug_layout')
    check(label + '：打开时中西文都是 10.5', before.sizes.join() === '10.5/10.5', before.sizes)
    const out = await exportDocx()
    const saved = await (await JSZip.loadAsync(Uint8Array.from(out))).file('word/styles.xml').async('string')
    const sz = /<w:docDefaults>[\s\S]*?<w:sz w:val="(\d+)"/.exec(saved)?.[1]
    check(label + '：存盘的缺省字号是 21', sz === '21', sz)
    await ok('load_document', { name: 'a.docx', bytes: out, authorName: '测试用户' })
    const after = await ok('debug_layout')
    check(label + '：重开后字号与每页首段不变（多页）', before.starts.length > 1 && JSON.stringify([after.sizes, after.starts]) === JSON.stringify([before.sizes, before.starts]), { before, after })
  }
} finally { await browser.close(); server.close() }
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
