#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// A page without a header or footer in the file has none after saving either (dev-board#3235). Through the host's own
// relay, in the real engine: saved as it is, typed in and saved twice, opened again and saved. What the user puts into
// the headers and footers of the even and the first pages stays. The page colour Word needs for the line of an empty
// header stays too.
//   node tests/lowa-e2e/docx-unwritten-headers.mjs
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { docx } from './fixtures/untouched-text-docx.mjs'

const TYPED = 'ZQX改动处', keep = process.env.LOWA_E2E_OUT
const p = (text, properties = '') => `<w:p>${properties && `<w:pPr>${properties}</w:pPr>`}<w:r><w:t xml:space="preserve">${text}</w:t></w:r></w:p>`
// As WPS writes them: the "header" style has a line below.
const STYLES = '<w:style w:type="paragraph" w:default="1" w:styleId="a"><w:name w:val="Normal"/><w:pPr><w:widowControl w:val="0"/><w:jc w:val="both"/></w:pPr></w:style>'
  + '<w:style w:type="paragraph" w:styleId="a3"><w:name w:val="header"/><w:basedOn w:val="a"/><w:pPr><w:pBdr><w:bottom w:val="single" w:sz="6" w:space="1" w:color="auto"/></w:pBdr><w:snapToGrid w:val="0"/><w:jc w:val="center"/></w:pPr></w:style>'
  + '<w:style w:type="paragraph" w:styleId="a4"><w:name w:val="footer"/><w:basedOn w:val="a"/><w:pPr><w:snapToGrid w:val="0"/><w:jc w:val="left"/></w:pPr></w:style>'
/** One object for each section: { 'header default': words, …, titlePg }. */
async function file(sections, { evenAndOdd = false, background = '' } = {}) {
  const headers = {}
  const body = sections.map(({ titlePg, ...kinds }, i) => {
    const refs = Object.entries(kinds).map(([kind, words]) => {
      const [part, when] = kind.split(' '), id = part + when + i
      headers[id] = p(words, `<w:pStyle w:val="${part === 'header' ? 'a3' : 'a4'}"/>`)
      return `<w:${part}Reference w:type="${when}" r:id="${id}"/>`
    })
    const properties = `<w:sectPr>${refs.join('')}<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1800" w:bottom="1440" w:left="1800" w:header="851" w:footer="992" w:gutter="0"/>${titlePg ? '<w:titlePg/>' : ''}</w:sectPr>`
    return p(`第${i + 1}节正文`) + p('第二页', '<w:pageBreakBefore/>') + (i < sections.length - 1 ? p(`第${i + 1}节末`, properties) : p('最后一段') + properties)
  }).join('')
  const zip = await JSZip.loadAsync(await docx(body, { headers, evenAndOdd }))
  const add = async (name, before, text) => zip.file(name, (await zip.file(name).async('string')).replace(before, text + before))
  zip.file('word/styles.xml', `<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">${STYLES}</w:styles>`)
  await add('[Content_Types].xml', '</Types>', '<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>')
  await add('word/_rels/document.xml.rels', '</Relationships>', '<Relationship Id="styles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>')
  await add('word/document.xml', '<w:body>', background)
  return zip.generateAsync({ type: 'uint8array' })
}
/** What Word shows: the page colour, and for each section the words of each kind in use, its own or those of the section before. */
async function shown(bytes) {
  const zip = await JSZip.loadAsync(bytes), read = async name => await zip.file(name)?.async('string') || ''
  const xml = await read('word/document.xml'), alternating = /<w:evenAndOddHeaders\/>/.test(await read('word/settings.xml'))
  const targets = Object.fromEntries([...(await read('word/_rels/document.xml.rels')).matchAll(/<Relationship\s[^>]*>/g)].map(([tag]) => [tag.match(/\sId="([^"]*)"/)[1], tag.match(/\sTarget="([^"]*)"/)[1]]))
  const current = {}, sections = []
  for (const [one] of xml.matchAll(/<w:sectPr(?=[\s>])[\s\S]*?<\/w:sectPr>/g)) {
    for (const [tag, part] of one.matchAll(/<w:(header|footer)Reference[^>]*>/g)) {
      const text = await read('word/' + targets[tag.match(/r:id="([^"]*)"/)[1]])
      current[part + ' ' + tag.match(/w:type="(\w+)"/)[1]] = [...text.matchAll(/<w:t(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join('') || '(empty)'
    }
    const titlePg = /<w:titlePg\/>/.test(one)
    sections.push(Object.fromEntries(Object.entries(current).filter(([kind]) => kind.endsWith('default') || (kind.endsWith('first') ? titlePg : alternating)).sort()))
  }
  return { background: xml.match(/<w:background[^>]*>/)?.[0] || '', sections }
}

const ONE = { 'header default': '某某合同' }, HEAD = { ...ONE, 'footer default': '第一页' }
/** [name, file, what the user puts where: [kind, words]] */
const cases = [
  ['even pages without a header', await file([HEAD], { evenAndOdd: true })],
  ['even pages with a footer only', await file([{ ...HEAD, 'footer even': '偶数页' }], { evenAndOdd: true })],
  ['first page without a header', await file([{ ...HEAD, titlePg: true }])],
  ['sections: the later ones show those before them', await file([{ ...ONE, 'header first': '封面', titlePg: true }, { titlePg: true }, { 'header default': '附件', titlePg: true }])],
  ['sections: the first page of a later one has its own', await file([{ ...ONE, titlePg: true }, { 'header first': '附件封面', titlePg: true }])],
  ['sections: even pages of a later one have their own', await file([HEAD, { 'header even': '附件偶数页' }, {}], { evenAndOdd: true })],
  ['no header at all, and a page colour', await file([{}], { background: '<w:background w:color="FFFFFF"/>' })],
  ['the user writes on the even pages', await file([HEAD], { evenAndOdd: true }), ['header even', '用户写的']],
  ['the user writes the usual header on the even pages', await file([HEAD], { evenAndOdd: true }), ['header even', HEAD['header default']]],
  ['the user writes the usual footer on the even pages', await file([HEAD], { evenAndOdd: true }), ['footer even', HEAD['footer default']]],
  ['the user writes the usual header on the first page', await file([{ ...HEAD, titlePg: true }]), ['header first', HEAD['header default']]],
  ['the user writes the usual footer on the first page', await file([{ ...HEAD, titlePg: true }]), ['footer first', HEAD['footer default']]],
]

const DEBUG = `
  debug_write(p) { // what the user types into the header or footer of an even or a first page, without tracking: no mark tells it apart
    const tracked = xModel.getPropertyValue('RecordChanges');
    xModel.setPropertyValue('RecordChanges', false);
    const styles = xModel.getStyleFamilies().getByName('PageStyles');
    for (const name of styles.getElementNames()) {
      const one = styles.getByName(name);
      if (one.getPropertyValue(p.part + 'IsOn')) one.getPropertyValue(p.part + 'Text' + p.of).setString(p.text);
    }
    xModel.setPropertyValue('RecordChanges', tracked);
    return { success: true };
  },
`
function patchServed(urlPath, content) {
  if (urlPath === '/office_thread.js') {
    const s = content.toString('utf8')
    assert.ok(s.includes('const EXEC = {'), 'office_thread.js: anchor missing')
    return Buffer.from(s.replace('const EXEC = {', 'const EXEC = {\n' + DEBUG), 'utf8')
  }
  if (/^\/assets\/editor-.*\.js$/.test(urlPath)) return Buffer.from(content.toString('utf8').replace(/(["'])get_hyperlink_at_cursor\1/, '$&,"debug_write"'), 'utf8')
  return content
}

preflight()
if (keep) fs.mkdirSync(keep, { recursive: true })
const server = await startServer({ patchServed }), browser = await launchBrowser(await loadPuppeteer())
let failed = 0
try {
  const page = await openEditor(browser, { clipboard: false })
  let receive
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    return answer.bytes ? { ...answer, bytes: new Uint8Array(Buffer.from(answer.bytes, 'base64')) } : answer
  }
  const relay = createRelayExecutor({
    subscribe: handler => { receive = handler; return () => {} },
    send: ({ __lo, reqId, action, params }) => { inPage(action, params).then(result => receive({ __lo, type: 'result', reqId, result })) },
  })
  const run = async (action, params) => {
    const result = await relay.executeCommand(action, params)
    assert.equal(result.success, true, action + ': ' + JSON.stringify(result).slice(0, 300))
    return result
  }
  for (const [name, source, written] of cases) {
    try {
      const expected = await shown(source)
      const check = async step => {
        const { bytes } = await run('export_document', { name: 'a.docx' })
        if (keep) fs.writeFileSync(path.join(keep, `${name.replace(/\W+/g, '-')}-${step}.docx`), bytes)
        assert.deepEqual(await shown(bytes), expected, step)
        return bytes
      }
      await run('load_document', { name: 'a.docx', bytes: source })
      await check('untouched')
      if (written) {
        const [kind, text] = written, [part, of] = kind.split(' ')
        await run('debug_write', { part: part === 'header' ? 'Header' : 'Footer', of: of === 'even' ? 'Left' : 'First', text })
        for (const one of expected.sections) one[kind] = text
      }
      await run('insert_at_cursor', { text: TYPED })
      await check('saved')
      const saved = await check('again')
      const text = await (await JSZip.loadAsync(saved)).file('word/document.xml').async('string')
      assert.ok([...text.matchAll(/<w:t(?: [^>]*)?>([^<]*)/g)].map(m => m[1]).join('').includes(TYPED), 'the typed word is saved')
      await run('load_document', { name: 'a.docx', bytes: saved })
      await check('reopened')
      console.log('PASS', name)
    } catch (error) { failed++; console.log('FAIL', name + '\n' + error.message.slice(0, 1500)) }
  }
} finally { await browser.close(); server.close() }
console.log(`${cases.length - failed} of ${cases.length} passed`)
if (failed) process.exit(1)
