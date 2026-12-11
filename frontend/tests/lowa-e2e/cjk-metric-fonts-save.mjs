#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Real-engine check (dev-board#2231): the metric faces (AWD Song/Hei/Sans Metric) render 宋体/黑体/微软雅黑 text
// without SimSun installed, but they are internal. They are never offered in the font list, and a document edited
// and saved with them keeps its own font names: no AWD … Metric in w:rFonts, styles.xml or fontTable.xml.
//
// Run:  node tests/lowa-e2e/cjk-metric-fonts-save.mjs   (from frontend/, after fetch-lowa-assets.js --fonts-only)
// Env:  as _boot.mjs (LOWA_ENGINE_DIR / PUPPETEER_EXECUTABLE_PATH / LOWA_E2E_PORT)
import { createRequire } from 'node:module'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const AdmZip = createRequire(import.meta.url)('adm-zip')
preflight()
const METRIC = /AWD (Song|Hei|Sans) Metric/

function fixture() {
  const run = (font, text) => `<w:r><w:rPr><w:rFonts w:ascii="${font}" w:hAnsi="${font}" w:eastAsia="${font}"/><w:sz w:val="24"/></w:rPr><w:t>${text}</w:t></w:r>`
  const p = (font, text) => `<w:p><w:pPr><w:rPr><w:rFonts w:ascii="${font}" w:hAnsi="${font}" w:eastAsia="${font}"/></w:rPr></w:pPr>${run(font, text)}</w:p>`
  const zip = new AdmZip()
  zip.addFile('[Content_Types].xml', Buffer.from('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'))
  zip.addFile('_rels/.rels', Buffer.from('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'))
  zip.addFile('word/document.xml', Buffer.from('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>'
    + p('宋体', '第一条 甲方应于十日内付款。') + p('黑体', '第二条 乙方应于收款后交货。') + p('微软雅黑', '第三条 争议提交仲裁。') + p('SimSun', 'Article 4 SimSun text.')
    + '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="851" w:footer="992" w:gutter="0"/><w:docGrid w:type="lines" w:linePitch="312"/></w:sectPr></w:body></w:document>'))
  return zip.toBuffer()
}

const server = await startServer()
const browser = await launchBrowser(await loadPuppeteer())
let passed = 0, failed = 0
function check(label, cond, detail) {
  if (cond) { passed++; console.log('  PASS ' + label) }
  else { failed++; console.log('  FAIL ' + label + (detail ? '  [' + detail + ']' : '')) }
}
try {
  const page = await openEditor(browser, { clipboard: false })
  page.on('pageerror', (e) => console.error('PAGE ERROR:', e.message))
  const exec = (a, p = {}) => page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p)

  console.log('\n[1] the metric faces are registered but never listed')
  const all = (await exec('list_fonts', { includeHidden: true })).families || []
  const shown = (await exec('list_fonts')).families || []
  for (const f of ['AWD Song Metric', 'AWD Hei Metric', 'AWD Sans Metric']) check(f + ' is registered (collection face loaded)', all.includes(f), all.filter((x) => /AWD|Noto/.test(x)).join(','))
  check('Noto Sans SC / Noto Serif SC still registered (face 0)', all.includes('Noto Sans SC') && all.includes('Noto Serif SC'))
  check('the font list offers no AWD … Metric', !shown.some((f) => METRIC.test(f)), shown.filter((f) => METRIC.test(f)).join(','))

  console.log('\n[2] edit and save a 宋体/黑体/微软雅黑 document: its own font names are kept')
  const r = await exec('load_document', { name: 'metric-fonts.docx', bytes: Array.from(fixture()) })
  check('load', r && r.success, JSON.stringify(r).slice(0, 200))
  const ins = await exec('insert_at_cursor', { text: '补充：' })
  check('typed into the 宋体 paragraph', ins && ins.success !== false, JSON.stringify(ins).slice(0, 200))
  const b64 = await page.evaluate(async () => {
    const e = await window.__loExecutor.executeCommand('export_document', { name: 'metric-fonts.docx' })
    if (!e || !e.success) return null
    const u8 = e.bytes instanceof Uint8Array ? e.bytes : new Uint8Array(Object.values(e.bytes))
    let s = ''
    for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000))
    return btoa(s)
  })
  check('export_document', !!b64)
  const zip = new AdmZip(Buffer.from(b64 || '', 'base64'))
  const part = (n) => { const e = zip.getEntry(n); return e ? zip.readAsText(e) : '' }
  const doc = part('word/document.xml'), styles = part('word/styles.xml'), fontTable = part('word/fontTable.xml')
  check('the edit is saved', doc.includes('补充：'))
  const rFonts = [...doc.matchAll(/<w:rFonts [^>]*>/g)].map((m) => m[0])
  for (const f of ['宋体', '黑体', '微软雅黑', 'SimSun']) check('w:rFonts keeps ' + f, rFonts.some((x) => x.includes('"' + f + '"')))
  check('no AWD … Metric in any w:rFonts of document.xml', !rFonts.some((x) => METRIC.test(x)), rFonts.filter((x) => METRIC.test(x)).join(' '))
  check('no AWD … Metric font name in styles.xml', !METRIC.test(styles))
  check('no AWD … Metric font in fontTable.xml', fontTable !== '' && !METRIC.test(fontTable), (fontTable.match(/w:name="[^"]*"/g) || []).join(' '))
} finally {
  await browser.close(); server.close()
}
console.log('\n结果 / result: ' + passed + ' passed, ' + failed + ' failed')
process.exit(failed ? 1 : 0)
