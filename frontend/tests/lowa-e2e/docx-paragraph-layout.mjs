#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Punctuation over the margin, narrow punctuation at the start of a line and the size of the paper are saved as the
// opened file has them (dev-board#2775). Through the host's own relay, in the real engine: saved twice, opened and saved
// again, with and without changes by the user. Also says what the engine still does by itself.
//   node tests/lowa-e2e/docx-paragraph-layout.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx } from './fixtures/untouched-text-docx.mjs'

const keep = process.env.LOWA_E2E_OUT
const ON = '<w:overflowPunct/>', OFF = '<w:overflowPunct w:val="0"/>', TOP = '<w:topLinePunct/>', NO_TOP = '<w:topLinePunct w:val="0"/>'
const CNF = '<w:cnfStyle w:val="000000100000"/>'
const p = (text, own = '') => `<w:p>${own && `<w:pPr>${own}</w:pPr>`}<w:r><w:t>${text}</w:t></w:r></w:p>`
const sect = (w, h, more = '') => `<w:sectPr><w:pgSz w:w="${w}" w:h="${h}"${more}/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr>`
const vml = inner => `<w:p><w:r><w:pict xmlns:v="urn:schemas-microsoft-com:vml"><v:shapetype id="_x0000_t202" coordsize="21600,21600" o:spt="202" path="m,l,21600r21600,l21600,xe" xmlns:o="urn:schemas-microsoft-com:office:office"/><v:shape id="old" type="#_x0000_t202" style="position:absolute;margin-left:0;margin-top:120pt;width:200pt;height:90pt"><v:textbox><w:txbxContent>${inner}</w:txbxContent></v:textbox></v:shape></w:pict></w:r></w:p>`
const wps = inner => `<w:p><w:r><mc:AlternateContent xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"><mc:Choice xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape" Requires="wps"><w:drawing><wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="2540000" cy="1143000"/><wp:docPr id="1" name="s"/><a:graphic><a:graphicData uri="http://schemas.microsoft.com/office/word/2010/wordprocessingShape"><wps:wsp><wps:cNvSpPr/><wps:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="2540000" cy="1143000"/></a:xfrm><a:prstGeom prst="ellipse"><a:avLst/></a:prstGeom></wps:spPr><wps:txbx><w:txbxContent>${inner}</w:txbxContent></wps:txbx><wps:bodyPr/></wps:wsp></a:graphicData></a:graphic></wp:inline></w:drawing></mc:Choice><mc:Fallback/></mc:AlternateContent></w:r></w:p>`
const comment = inner => `<w:comment w:id="5" w:author="王五" w:date="2026-12-01T00:00:00Z" w:initials="W">${inner}</w:comment>`
const noted = '<w:p><w:commentRangeStart w:id="5"/><w:r><w:t>有批注</w:t></w:r><w:commentRangeEnd w:id="5"/><w:r><w:commentReference w:id="5"/></w:r></w:p>'
const DEFAULTS = '<w:docDefaults><w:rPrDefault/><w:pPrDefault/></w:docDefaults>'
async function file(body, { styles, defaults = DEFAULTS, ...parts } = {}) {
  const bytes = await docx(body, parts)
  if (!styles) return bytes
  const zip = await JSZip.loadAsync(bytes), add = async (name, before, text) => zip.file(name, (await zip.file(name).async('string')).replace(before, text + before))
  zip.file('word/styles.xml', `<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">${defaults}<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>${styles}</w:styles>`)
  await add('[Content_Types].xml', '</Types>', '<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>')
  await add('word/_rels/document.xml.rels', '</Relationships>', '<Relationship Id="styles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>')
  return zip.generateAsync({ type: 'uint8array' })
}
const said = (own, name) => { const tag = own.match(new RegExp(`<w:${name}[ />][^>]*>?`))?.[0]; return !tag ? '-' : /"(?:0|false|off)"/.test(tag) ? 'off' : 'on' }
/** Of each paragraph with words, and each style of ours: `words overflowPunct topLinePunct`, then its w:cnfStyle if it has one; and the papers. */
async function look(bytes) {
  const zip = await JSZip.loadAsync(bytes), found = []
  for (const name of Object.keys(zip.files).filter(n => /^word\/(document|header\d*|footnotes|comments)\.xml$/.test(n)).sort()) {
    const xml = (await zip.file(name).async('string')).replace(/<mc:Fallback>[^]*?<\/mc:Fallback>/g, '')
    for (const [, own = '', words] of xml.matchAll(/<w:p(?: [^>]*)?>(?:<w:pPr>((?:(?!<w:p[ >]|<\/w:p>)[^])*?)<\/w:pPr>)?(?:(?!<w:p[ >]|<\/w:p>)[^])*?<w:t(?: [^>]*)?>([^<]*)/g)) {
      const [now, was] = own.split('<w:pPrChange')
      const line = [words, said(now, 'overflowPunct'), said(now, 'topLinePunct'), ...(now.match(/cnfStyle w:val="(\d+)/)?.slice(1) || []), ...(was ? ['was', said(was, 'overflowPunct'), said(was, 'topLinePunct')] : [])].join(' ')
      // The engine writes one header as three.
      if (!name.startsWith('word/header') || !found.includes(line)) found.push(line)
      // The order Word wants: this one before these.
      for (const [first, ...later] of [['overflowPunct', 'topLinePunct', 'spacing', 'jc', 'rPr'], ['topLinePunct', 'autoSpaceDE', 'spacing', 'ind', 'jc', 'cnfStyle', 'rPr']]) {
        const at = now.search(`<w:${first}[ />]`)
        if (at >= 0 && first === 'topLinePunct') for (const one of later) { const next = now.search(`<w:${one}[ />]`); assert.ok(next < 0 || next > at, `${words}: ${one} before ${first}: ${now}`) }
      }
    }
  }
  const styles = await zip.file('word/styles.xml')?.async('string') || ''
  for (const [, id, own] of styles.matchAll(/<w:style [^>]*w:styleId="(Our\w+)"[^]*?(?:<w:pPr>([^]*?)<\/w:pPr>[^]*?)?<\/w:style>/g)) found.push([id, said(own || '', 'overflowPunct'), said(own || '', 'topLinePunct')].join(' '))
  const sizes = [...(await zip.file('word/document.xml').async('string')).replace(/<w:sectPrChange[^]*?<\/w:sectPrChange>/g, '').matchAll(/<w:pgSz [^>]*>/g)].map(([tag]) => ['w', 'h', 'orient', 'code'].map(name => tag.match(new RegExp(` w:${name}="(\\w+)"`))?.[1]).filter(Boolean).join(' '))
  return { found, sizes }
}
const select = words => ['probe_js', { code: `const d = xModel.createSearchDescriptor(); d.setSearchString(${JSON.stringify(words)}); ctrl.select(xModel.findFirst(d))` }]

const styles = `<w:style w:type="paragraph" w:styleId="OurOff"><w:name w:val="OurOff"/><w:basedOn w:val="Normal"/><w:pPr>${OFF}${TOP}</w:pPr></w:style><w:style w:type="paragraph" w:styleId="OurOn"><w:name w:val="OurOn"/><w:basedOn w:val="OurOff"/><w:pPr>${ON}${NO_TOP}</w:pPr></w:style>`
const forms = p('甲', ON + TOP) + p('乙', OFF + NO_TOP) + p('丙') + p('丁', `${TOP}<w:autoSpaceDE w:val="0"/><w:spacing w:line="400" w:lineRule="exact"/><w:ind w:left="420"/><w:jc w:val="both"/>${CNF}<w:rPr><w:b/></w:rPr>`) + p('戊', '<w:pStyle w:val="OurOff"/>') + p('己', `<w:pStyle w:val="OurOn"/>${OFF}`)
  + `<w:tbl><w:tblPr><w:tblW w:w="5000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="5000"/></w:tblGrid><w:tr><w:tc><w:tcPr><w:tcW w:w="5000" w:type="dxa"/></w:tcPr>${p('格', TOP + CNF)}${p('格二', ON + CNF)}</w:tc></w:tr></w:tbl>`
  + p('改', `${ON}${TOP}<w:jc w:val="center"/><w:pPrChange w:id="7" w:author="甲" w:date="2026-12-01T00:00:00Z"><w:pPr>${OFF}${NO_TOP}<w:jc w:val="left"/></w:pPr></w:pPrChange>`)
const FORMS = ['甲 on on', '乙 off off', '丙 - -', '丁 - on 000000100000', '戊 - -', '己 off -', '格 - on 000000100000', '格二 on - 000000100000', '改 on on was off off', 'OurOff off on', 'OurOn on off']
const WPS = '11910 16840', papers = p('一', sect(11910, 16840)) + p('二', sect(16840, 11910, ' w:orient="landscape" w:code="9"')) + p('三', sect(10433, 14742)) + p('四', sect(12240, 15840)) + p('五') + sect(11910, 16840)
const PAPERS = [WPS, '16840 11910 landscape 9', '10433 14742', '12240 15840', WPS]
// name: [body, parts, expected, expected papers, what the user does]
const CASES = {
  'every form': [forms, { styles }, FORMS],
  // Without w:docDefaults the engine writes what a style has into its paragraphs too.
  'no defaults': [forms, { styles, defaults: '' }, FORMS.map(line => line === '戊 - -' ? '戊 off on' : line)],
  'header and footnote': [p('正文') + `<w:p><w:r><w:t>注</w:t></w:r><w:r><w:footnoteReference w:id="2"/></w:r></w:p><w:sectPr><w:headerReference w:type="default" r:id="header1"/><w:pgSz w:w="11906" w:h="16838"/></w:sectPr>`, { headers: { header1: p('眉', OFF + TOP) }, footnotes: { 2: p('脚', ON + NO_TOP) } }, ['正文 - -', '注 - -', '脚 on off', '眉 off on']],
  'text boxes that say nothing': [p('正文', ON) + wps(p('图') + p('图二')) + vml(p('框')), {}, ['正文 on -', '图 - -', '图二 - -', '框 - -']],
  'text boxes with it on': [wps(p('图', ON) + p('图二', ON + TOP)) + vml(p('框', ON + TOP)), {}, ['图 on -', '图二 on on', '框 on on']],
  'text boxes with it off': [wps(p('图', OFF) + p('图二', OFF + TOP)) + vml(p('框', OFF)), {}, ['图 off -', '图二 off on', '框 off -']],
  'comments that say nothing': [noted, { comments: comment(p('批') + p('批二')) }, ['批 - -', '批二 - -', '有批注 - -']],
  'comments with it on': [noted, { comments: comment(p('批', ON) + p('批二', ON)) }, ['批 on -', '批二 on -', '有批注 - -']],
  'paper': [papers, {}, ['一 - -', '二 - -', '三 - -', '四 - -', '五 - -'], PAPERS],
  'words changed': [forms, { styles }, ['甲改 on on', ...FORMS.slice(1)], , [select('甲'), ['insert_at_cursor', { text: '甲改', replaceSelection: true }]]],
  'a paragraph put before, one split, one deleted': [p('甲', ON + TOP) + p('乙丙', OFF + NO_TOP) + p('丁', TOP) + p('戊'), {}, ['新 - -', '甲 on on', '乙 off off', '丙 off off', '戊 - -'], , [
    ['probe_js', { code: `const t = xModel.getText(), c = t.createTextCursor(); c.gotoEnd(false); t.insertControlCharacter(c, 0, false); t.insertString(c, '新', false)
      const find = s => { const d = xModel.createSearchDescriptor(); d.setSearchString(s); return xModel.findFirst(d) }
      const u = t.createTextCursorByRange(find('乙').getEnd()); t.insertControlCharacter(u, 0, false)
      const g = t.createTextCursorByRange(find('丁').getStart()); g.gotoNextParagraph(true); g.setString('')` }]]],
  'turned by the user': [papers, {}, ['一 - -', '二 - -', '三 - -', '四 - -', '五 - -'], ['16838 11906 landscape', ...PAPERS.slice(1)], [['set_page_setup', { orientation: 'landscape' }]]],
  'another paper chosen by the user': [papers, {}, ['一 - -', '二 - -', '三 - -', '四 - -', '五 - -'], ['8391 11906', ...PAPERS.slice(1)], [['set_page_setup', { width: 148, height: 210 }]]],
}

preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
// Tests only: `probe_js` runs code beside the document, for what a user does by mouse.
const patchServed = (url, content) => url.endsWith('/office_thread.js') ? Buffer.from(content.toString().replace('const EXEC = {', '$& probe_js(p) { eval(p.code); return { success: true } },'))
  : /^\/assets\/editor-.*\.js$/.test(url) ? Buffer.from(content.toString().replace(/(['"`])get_hyperlink_at_cursor\1/, '$&,"probe_js"')) : content
const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive, raw
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      for (const key of ['bytes', 'baselineBytes']) if (result[key]) result[key] = btoa(Array.from(new Uint8Array(result[key]), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    for (const key of ['bytes', 'baselineBytes']) if (answer[key]) answer[key] = new Uint8Array(Buffer.from(answer[key], 'base64'))
    if (action === 'export_document') raw = answer.bytes
    return answer
  }
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result?.success, true, `${action}: ${JSON.stringify({ ...result, bytes: undefined, copy: undefined }).slice(0, 300)}`)
    return result
  }
  const load = bytes => run('load_document', { name: 'a.docx', fileType: 'docx', baseline: true, bytes }), save = async () => (await run('export_document', { name: 'a.docx' })).bytes
  for (const [name, [body, parts, expected, sizes, steps = []]] of Object.entries(CASES)) {
    try {
      const source = await file(body, parts), { baselineBytes } = await load(source), keepAs = (time, bytes) => keep && fs.writeFileSync(path.join(keep, `${name.replace(/\W+/g, '-')}-${time}.docx`), bytes)
      const check = async (bytes, time) => {
        const seen = await look(bytes)
        keepAs(time, bytes)
        assert.deepEqual(seen.found.toSorted(), expected.toSorted(), time)
        if (sizes) assert.deepEqual(seen.sizes, sizes, time)
      }
      keepAs('given', source)
      if (!steps.length) await check(baselineBytes, 'on opening')
      for (const [action, params] of steps) await run(action, params)
      const first = await save()
      keepAs('engine', raw)
      if (name === 'every form') assert.match((await look(raw)).found.join(), /甲 on -.*乙 off -/, 'the engine is given the opposite and writes what the file has; it drops topLinePunct. If not, docxParagraphLayout.js has to change')
      await check(first, 'saved')
      await check(await save(), 'saved again')
      await load(first)
      await check(await save(), 'opened again')
      console.log('PASS', name)
    } catch (error) { failed++; console.error(`FAIL ${name}\n     ` + String(error.message).replace(/\n/g, '\n     ')) }
  }
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
