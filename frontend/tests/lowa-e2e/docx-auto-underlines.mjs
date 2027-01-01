#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The blanks of a contract stay visible: an underline whose color is automatic is saved as automatic, not as white.
// Through the host's own relay, in the real engine: typed in and saved three times, then opened and saved again. White
// and other colors stay as they are, and so does a color the user chooses in the editor.
//   node tests/lowa-e2e/docx-auto-underlines.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx } from './fixtures/untouched-text-docx.mjs'

const keep = process.env.LOWA_E2E_OUT
const u = color => `<w:u w:val="single"${color ? ` w:color="${color}"` : ''}/>`
const r = (text, properties = '') => `<w:r>${properties && `<w:rPr>${properties}</w:rPr>`}<w:t xml:space="preserve">${text}</w:t></w:r>`
const p = (inner, properties = '') => `<w:p>${properties && `<w:pPr>${properties}</w:pPr>`}${inner}</w:p>`
const was = properties => `<w:rPrChange w:id="90" w:author="张三" w:date="2026-12-01T00:00:00Z"><w:rPr>${properties}</w:rPr></w:rPrChange>`
const BOX = `<w:r><w:drawing><wp:inline><wp:extent cx="1800000" cy="600000"/><wp:docPr id="5" name="box"/><a:graphic><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:cNvSpPr txBox="1"/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="1800000" cy="600000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></wps:spPr><wps:txbx><w:txbxContent>${p(r('框中填空', u('auto')))}</w:txbxContent></wps:txbx><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>`

// Words -> what their underline has to be after saving. Each is a run of its own.
const RUNS = {
  甲方填空: [u('auto'), 'auto'], 红字填空: ['<w:color w:val="FF0000"/>' + u('auto'), 'auto'], 样式红线: ['<w:rStyle w:val="Red"/>' + u('auto'), 'auto'],
  本来白线: [u('FFFFFF'), 'FFFFFF'], 本来蓝线: [u('0000FF'), '0000FF'], 没写颜色: [u(), undefined],
  改前有线: ['<w:b/>' + was(u('auto')), undefined], 改前红线: [u('auto') + was(u('FF0000')), 'auto'],
  用户改绿: [u('auto'), '00B050'], 用户改白: [u('auto'), 'FFFFFF'],
}
const EVERYWHERE = { ...Object.fromEntries(Object.entries(RUNS).map(([words, [, color]]) => [words, color])),
  格中填空: 'auto', 框中填空: 'auto', 页眉填空: 'auto', 页脚填空: 'auto', 脚注填空: 'auto', 尾注填空: 'auto' }

async function contract() {
  const cell = inner => `<w:tc><w:tcPr><w:tcW w:w="4500" w:type="dxa"/></w:tcPr>${p(inner)}</w:tc>`
  const body = Object.entries(RUNS).map(([words, [properties]]) => p(r(words, properties))).join('') +
    p(r('样式填空', '<w:rStyle w:val="Blank"/>')) + p(r('编号填空'), '<w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr>') +
    `<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4500"/><w:gridCol w:w="4500"/></w:tblGrid><w:tr>${cell(r('格中填空', u('auto')))}${cell(r('格'))}</w:tr></w:tbl>` +
    p(BOX) + p(r('注') + '<w:r><w:footnoteReference w:id="2"/></w:r><w:r><w:endnoteReference w:id="2"/></w:r>') +
    '<w:sectPr><w:headerReference w:type="default" r:id="header1"/><w:footerReference w:type="default" r:id="footer1"/><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1800" w:bottom="1440" w:left="1800" w:header="851" w:footer="992" w:gutter="0"/></w:sectPr>'
  const zip = await JSZip.loadAsync(await docx(body, { headers: { header1: p(r('页眉填空', u('auto'))), footer1: p(r('页脚填空', u('auto'))) },
    footnotes: { 2: p(r('脚注填空', u('auto'))) }, endnotes: { 2: p(r('尾注填空', u('auto'))) } }))
  const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', add = async (name, before, text) => zip.file(name, (await zip.file(name).async('string')).replace(before, text + before))
  const style = (id, color) => `<w:style w:type="character" w:customStyle="1" w:styleId="${id}"><w:name w:val="${id}"/><w:rPr>${u(color)}</w:rPr></w:style>`
  zip.file('word/styles.xml', `<w:styles ${W}>${style('Blank', 'auto')}${style('Red', 'FF0000')}</w:styles>`)
  zip.file('word/numbering.xml', `<w:numbering ${W}><w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/><w:lvlJc w:val="left"/><w:rPr>${u('auto')}</w:rPr></w:lvl></w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num></w:numbering>`)
  for (const name of ['styles', 'numbering']) {
    await add('[Content_Types].xml', '</Types>', `<Override PartName="/word/${name}.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.${name}+xml"/>`)
    await add('word/_rels/document.xml.rels', '</Relationships>', `<Relationship Id="${name}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/${name}" Target="${name}.xml"/>`)
  }
  return zip.generateAsync({ type: 'uint8array' })
}

/** The underline color of each piece of words, by what the piece is; `null` where there is no underline. */
async function underlines(bytes) {
  const zip = await JSZip.loadAsync(bytes), found = {}, all = []
  for (const name of Object.keys(zip.files).filter(one => /^word\/[^/]+\.xml$/.test(one))) {
    const xml = (await zip.file(name).async('string')).replace(/<mc:Fallback>[\s\S]*?<\/mc:Fallback>/g, '')
    for (const [tag] of xml.matchAll(/<w:u\s[^>]*>/g)) all.push(tag.match(/w:color="([^"]*)"/)?.[1])
    for (const [run] of xml.matchAll(/<w:r>(?:(?!<w:r>|<\/w:r>)[\s\S])*<\/w:r>/g)) {
      const words = run.match(/<w:t(?: [^>]*)?>([^<]*)/)?.[1]
      if (words in EVERYWHERE) found[words] = run.replace(/<w:rPrChange[\s\S]*?<\/w:rPrChange>/, '').match(/<w:u\s[^>]*>/)?.[0].match(/w:color="([^"]*)"/)?.[1]
      const before = run.match(/<w:rPrChange[\s\S]*?<\/w:rPrChange>/)?.[0].match(/<w:u\s[^>]*>/)?.[0].match(/w:color="([^"]*)"/)?.[1]
      if (before) found[words + '，旧格式'] = before
    }
    if (name === 'word/styles.xml') found.样式 = xml.match(/w:styleId="Blank"[\s\S]*?<\/w:style>/)?.[0].match(/<w:u\s[^>]*>/)?.[0].match(/w:color="([^"]*)"/)?.[1]
    if (name === 'word/numbering.xml') found.编号 = xml.match(/<w:u\s[^>]*>/)?.[0].match(/w:color="([^"]*)"/)?.[1]
  }
  return { found, all }
}

const DEBUG = `
  debug_underline_color(p) { // what the user does in the character dialog
    const search = xModel.createSearchDescriptor();
    search.setSearchString(p.words);
    const at = xModel.findFirst(search);
    at.setPropertyValue('CharUnderlineHasColor', true);
    at.setPropertyValue('CharUnderlineColor', p.to);
    return { success: true };
  },
`
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    assert.ok(s.includes('const EXEC = {'), 'office_thread.js: anchor missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) return Buffer.from(content.toString('utf8').replace(/(["'])get_hyperlink_at_cursor\1/, '$&,"debug_underline_color"'), 'utf8')
  return content
}

preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive, written
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.bytes) answer.bytes = written = new Uint8Array(Buffer.from(answer.bytes, 'base64'))
    return answer
  }
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const ok = (action, result) => { assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300)); return result }
  const run = async (action, params) => ok(action, await relay.executeCommand(action, params))
  const check = async (name, work) => {
    try { await work(); console.log('PASS', name) } catch (error) { failed++; console.log('FAIL', name, '\n' + error.message.slice(0, 1500)) }
  }
  const source = await contract()

  await check('the engine itself still writes white; if not, docxUnderlines.js can go', async () => {
    ok('load_document', await inPage('load_document', { name: 'a.docx', bytes: source }))
    const { found } = await underlines(ok('export_document', await inPage('export_document', { name: 'a.docx' })).bytes)
    assert.equal(found.甲方填空, 'FFFFFF')
  })
  // The file has tracked changes, so the user's are tracked too, with what was there before.
  const expected = { ...EVERYWHERE, '改前有线，旧格式': 'auto', '改前红线，旧格式': 'FF0000', '用户改绿，旧格式': 'auto', '用户改白，旧格式': 'auto', 样式: 'auto', 编号: 'auto' }
  await run('load_document', { name: 'a.docx', bytes: source })
  for (const [words, to] of [['用户改绿', 0x00B050], ['用户改白', 0xFFFFFF]]) ok(words, await inPage('debug_underline_color', { words, to }))
  await run('insert_at_cursor', { text: 'ZQX改动处' })
  let bytes
  for (const time of ['first', 'second', 'third', 'opened again']) {
    await check('saved: ' + time, async () => {
      if (time === 'opened again') await run('load_document', { name: 'a.docx', bytes })
      bytes = (await run('export_document', { name: 'a.docx' })).bytes
      if (keep) { fs.writeFileSync(path.join(keep, time + '.docx'), bytes); fs.writeFileSync(path.join(keep, time + '-engine.docx'), written) }
      const { found, all } = await underlines(bytes)
      assert.deepEqual(found, expected)
      const known = new Set(['auto', 'FFFFFF', '0000FF', 'FF0000', '00B050', undefined])
      assert.deepEqual(all.filter(color => !known.has(color)), [], 'a stand-in was left in the file')
    })
  }
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
