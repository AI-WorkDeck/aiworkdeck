#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Date content controls bound to data that is no date, 「待定」 or 「2027年  月  日」 (dev-board#2775). Left to itself the engine
// writes that data where only a standard date may stand, so Word does not open the file, and makes the words
// 「1899年12月30日」. Through the host's own relay, in the real engine; every file is saved three times over and must be right
// each time. Also ordinary controls around whole paragraphs, which the engine writes as plain text ones: a page number in one and Word does not
// open the file.
//   node tests/lowa-e2e/docx-date-controls.mjs [pattern of case names]
// Env: LOWA_DIST_DIR, LOWA_ENGINE_DIR, LOWA_E2E_PORT, PUPPETEER_EXECUTABLE_PATH (see _boot.mjs); LOWA_E2E_OUT keeps the files.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { createRelayExecutor } from '../../src/composables/zetaOfficeRelay.js'
import { isStandardDate } from '../../src/utils/docxDateControls.js'
import { docx as plainDocx } from './fixtures/untouched-text-docx.mjs'

const keep = process.env.LOWA_E2E_OUT, DAY = '2027-01-01T00:00:00Z'
const STORE = '{55AF091B-3C7A-41E3-B477-F2FDAA23CFDA}', COVER = 'http://schemas.microsoft.com/office/2006/coverPageProps', OFFICE = 'http://schemas.openxmlformats.org/officeDocument/2006/'
const binding = (space, path) => `<w:dataBinding w:prefixMappings="xmlns:ns0='${space}'" w:xpath="${path}" w:storeItemID="${STORE}"/>`
const BOUND = binding(COVER, '/ns0:CoverPageProperties[1]/ns0:PublishDate[1]'), OWN = binding('urn:contract', '/ns0:合同[1]/ns0:签署日期[1]')
const p = inner => `<w:p>${inner}</w:p>`, r = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const control = (text, { date, bound, id = 96001 } = {}) => `<w:sdt><w:sdtPr><w:alias w:val="签署日期"/><w:id w:val="${id}"/>${bound === true ? BOUND : bound || ''}<w:date${date ? ` w:fullDate="${date}"` : ''}><w:dateFormat w:val="yyyy年M月d日"/><w:lid w:val="zh-CN"/><w:storeMappedDataAs w:val="dateTime"/><w:calendar w:val="gregorian"/></w:date></w:sdtPr><w:sdtContent>${r(text)}</w:sdtContent></w:sdt>`
const PAGE = [['begin'], [null, '<w:instrText xml:space="preserve"> PAGE </w:instrText>'], ['separate'], [null, '<w:t>1</w:t>'], ['end']].map(([type, inner]) => `<w:r>${inner || `<w:fldChar w:fldCharType="${type}"/>`}</w:r>`).join('')
const ordinary = (id, inner, kind = '') => `<w:sdt><w:sdtPr><w:id w:val="${id}"/>${kind}</w:sdtPr><w:sdtContent>${inner}</w:sdtContent></w:sdt>`
/** The ids of the controls that may hold text only. */
async function plainOnes(bytes) {
  const zip = await JSZip.loadAsync(bytes), ids = []
  for (const name of Object.keys(zip.files).filter(n => /^word\/(document|header\d*|footer\d*)\.xml$/.test(n))) {
    for (const [properties] of (await zip.file(name).async('string')).matchAll(/<w:sdtPr>[^]*?<\/w:sdtPr>/g)) if (/<w:text[\s/>]/.test(properties)) ids.push(properties.match(/<w:id w:val="([^"]*)"/)?.[1])
  }
  return ids
}
const contract = (...controls) => p(r('第一条 本合同自双方签字盖章之日起生效。')) + controls.map(c => p(r('签署日期：') + c)).join('') + p(r('甲方（盖章）：'))

/** With the part of the file that a bound control is bound to, which holds `stored`. */
async function docx(body, { stored = '', item = `<CoverPageProperties xmlns="${COVER}"><PublishDate>${stored}</PublishDate></CoverPageProperties>`, ...parts } = {}) {
  const zip = await JSZip.loadAsync(await plainDocx(body, parts)), add = async (name, end, tag) => zip.file(name, (await zip.file(name).async('string')).replace(end, tag + end))
  const rels = (type, target) => `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="${OFFICE}relationships/${type}" Target="${target}"/></Relationships>`
  zip.file('customXml/item1.xml', item)
  zip.file('customXml/itemProps1.xml', `<ds:datastoreItem ds:itemID="${STORE}" xmlns:ds="${OFFICE}customXml"/>`)
  zip.file('customXml/_rels/item1.xml.rels', rels('customXmlProps', 'itemProps1.xml'))
  await add('word/_rels/document.xml.rels', '</Relationships>', `<Relationship Id="store" Type="${OFFICE}relationships/customXml" Target="../customXml/item1.xml"/>`)
  await add('[Content_Types].xml', '</Types>', '<Override PartName="/customXml/itemProps1.xml" ContentType="application/vnd.openxmlformats-officedocument.customXmlProperties+xml"/>')
  return zip.generateAsync({ type: 'uint8array' })
}
/** Every date control as `words|date`, in the order of the parts; `bound` when it still says what it is bound to, and the data if that is neither these words nor this date, nor as `empty` as it was in the opened file, where Word takes the words of the control. */
async function dates(bytes, empty) {
  const zip = await JSZip.loadAsync(bytes), found = [], data = []
  for (const name of Object.keys(zip.files).filter(n => /^customXml\/item\d+\.xml$/.test(n))) data.push(...[...(await zip.file(name).async('string')).matchAll(/<(?:PublishDate|签署日期)(?:\/>|>([^<]*))/g)].map(m => m[1] || ''))
  for (const name of Object.keys(zip.files).filter(n => /^word\/(document|header\d*|footer\d*|footnotes)\.xml$/.test(n)).sort()) {
    for (const [sdt] of (await zip.file(name).async('string')).matchAll(/<w:sdt>(?:(?!<\/w:sdt>)[^])*<w:date[ />](?:(?!<\/w:sdt>)[^])*<\/w:sdt>/g)) {
      const full = sdt.match(/<w:date\s[^>]*w:fullDate="([^"]*)"/)?.[1]
      assert.ok(full === undefined || isStandardDate(full), `w:fullDate="${full}"`)
      const words = [...sdt.matchAll(/<w:t(?:\s[^>]*)?>([^<]*)/g)].map(m => m[1]).join(''), bound = sdt.includes('w:dataBinding')
      found.push(words + (full ? '|' + full.slice(0, 10) : '') + (bound ? ' bound' : '') + (bound && data.length && !data.some(d => d === words || (empty && !d) || (full && d.slice(0, 10) === full.slice(0, 10))) ? ` to 「${data}」` : ''))
    }
  }
  return found
}

/** The words of the first control, changed as a user types them: selected, then typed over. */
const inControl = (from, to) => [['probe_js', { code: `const d = xModel.createSearchDescriptor(); d.setSearchString(${JSON.stringify(from)}); ctrl.select(xModel.findFirst(d))` }], ['insert_at_cursor', { text: to, replaceSelection: true }]]
// What the calendar of the control does: the words and the date of the control.
const picked = (from, to, date) => [...inControl(from, to), ['probe_js', { code: `const ps = xModel.getText().createEnumeration(); while (ps.hasMoreElements()) { const qs = ps.nextElement().createEnumeration(); while (qs.hasMoreElements()) { const q = qs.nextElement(); if (q.getPropertyValue('TextPortionType') === 'ContentControl') q.getPropertyValue('ContentControl').setPropertyValue('CurrentDate', ${JSON.stringify(date)}) } }` }]]
const CASES = {
  'to be agreed': [contract(control('待定')), ['待定']],
  'blanks for month and day': [contract(control('2027年  月  日')), ['2027年  月  日']],
  'to be agreed, bound': [contract(control('待定', { bound: true })), ['待定 bound']],
  'blanks for month and day, bound': [contract(control('2027年  月  日', { bound: true })), ['2027年  月  日 bound']],
  'a date in words, bound': [contract(control('二〇二七年一月一日', { bound: true })), ['二〇二七年一月一日 bound']],
  // The data itself is no date: these are the ones the engine would write wrongly.
  'data to be agreed': [contract(control('待定', { bound: true })), ['待定 bound'], { stored: '待定' }],
  'data with blanks for month and day': [contract(control('2027年  月  日', { bound: true })), ['2027年  月  日 bound'], { stored: '2027年  月  日' }],
  'data with a date in words': [contract(control('二〇二七年一月一日', { bound: true })), ['二〇二七年一月一日 bound'], { stored: '二〇二七年一月一日' }],
  'data of the contract itself': [contract(control('待定', { bound: OWN })), ['待定 bound'], { item: '<合同 xmlns="urn:contract"><编号>1</编号><签署日期>待定</签署日期></合同>' }],
  'data of two years, and a date beside it': [contract(control('2012./2013.', { bound: true }), control('2027年1月1日', { date: DAY, id: 96002 })), ['2012./2013. bound', '2027年1月1日|2027-01-01'], { stored: '2012./2013.' }],
  'data the engine wrote for a date': [contract(control('2027年1月1日', { date: DAY, bound: true })), ['2027年1月1日|2027-01-01 bound'], { stored: '2027年1月1日' }],
  'data that is a date': [contract(control('2027年1月1日', { date: DAY, bound: true })), ['2027年1月1日|2027-01-01 bound'], { stored: '2027-01-01T00:00:00' }],
  'data that is a date without a time': [contract(control('2027年1月1日', { date: DAY, bound: true })), ['2027年1月1日|2027-01-01 bound'], { stored: '2027-01-01' }],
  'words the user typed over such data': [contract(control('待定', { bound: true })), ['另行通知 bound'], { stored: '待定' }, inControl('待定', '另行通知')],
  'a date the user picked over such data': [contract(control('待定', { bound: true })), ['2027年3月5日|2027-03-05 bound'], { stored: '待定' }, picked('待定', '2027年3月5日', '2027-03-05T00:00:00Z')],
  'a date': [contract(control('2027年1月1日', { date: DAY })), ['2027年1月1日|2027-01-01']],
  'two controls': [contract(control('待定'), control('2027年1月1日', { date: DAY, id: 96002 })), ['待定', '2027年1月1日|2027-01-01']],
  'in a header and a note': [contract(control('待定')) + p(r('正文') + '<w:r><w:footnoteReference w:id="1"/></w:r>') + '<w:sectPr><w:headerReference w:type="default" r:id="header1"/><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr>',
    ['待定', '未定', '另行通知', '另行通知'], { headers: { header1: p(control('另行通知', { id: 96003 })) }, footnotes: { 1: p('<w:r><w:footnoteRef/></w:r>' + control('未定', { id: 96002 })) } }],
  'a page number in an ordinary control': [contract() + ordinary(96010, p(PAGE)) + p(r('编号：') + ordinary(96011, r('甲方'), '<w:text/>')) + '<w:sectPr><w:headerReference w:type="default" r:id="header1"/><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr>',
    [], { headers: { header1: ordinary(96012, p(PAGE)) } }, [], ['96010', '96012']],
  // The engine leaves the date a control had, as Word does.
  'words the user typed for a date': [contract(control('2027年1月1日', { date: DAY })), ['待定|2027-01-01'], {}, inControl('2027年1月1日', '待定')],
  'words the user typed for other words': [contract(control('待定')), ['另行通知'], {}, inControl('待定', '另行通知')],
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
  let receive
  const written = [], marked = []     // the dates the engine itself wrote, and the controls it wrote as plain text ones
  const inPage = async (action, { bytes, ...params }) => {
    const answer = await page.evaluate(async (a, q, b64) => {
      if (b64) q.bytes = Uint8Array.from(atob(b64), c => c.charCodeAt(0))
      const result = { ...await window.__loExecutor.executeCommand(a, q) }
      if (result.bytes) result.bytes = btoa(Array.from(new Uint8Array(result.bytes), c => String.fromCharCode(c)).join(''))
      return result
    }, action, params, bytes && Buffer.from(bytes).toString('base64'))
    if (answer.bytes) answer.bytes = new Uint8Array(Buffer.from(answer.bytes, 'base64'))
    if (action === 'export_document' && answer.bytes) marked.push(...await plainOnes(answer.bytes))
    if (action === 'export_document' && answer.bytes) written.push(...[...(await (await JSZip.loadAsync(answer.bytes)).file('word/document.xml').async('string')).matchAll(/w:fullDate="([^"]*)"/g)].map(m => m[1]))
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
  // Files given in LOWA_E2E_FILES (joined by ':') are saved the same way; their dates must be standard ones.
  const given = (process.env.LOWA_E2E_FILES || '').split(':').filter(Boolean).map(f => [path.basename(f), [fs.readFileSync(f)]])
  for (const [name, [body, expected, parts, steps = [], turned = []]] of [...Object.entries(CASES), ...given]) {
    if (process.argv[2] && !name.includes(process.argv[2])) continue
    try {
      written.length = marked.length = 0
      let bytes = typeof body === 'string' ? await docx(body, parts) : new Uint8Array(body)
      const seen = [], had = await plainOnes(bytes)
      for (let round = 1; round <= 3; round++) {
        await run('load_document', { name: 'a.docx', bytes })
        if (round === 1) for (const [action, params] of steps) await run(action, params)
        bytes = (await run('export_document', { name: 'a.docx' })).bytes
        if (keep) fs.writeFileSync(path.join(keep, `${name.replace(/\W+/g, '-')}-${round}.docx`), bytes)
        seen.push(await dates(bytes, typeof body === 'string' && !parts?.stored && !parts?.item))
        assert.deepEqual((await plainOnes(bytes)).filter(id => id && !had.includes(id)), [], 'ordinary controls written as plain text ones')
        if (expected) assert.deepEqual(seen.at(-1), expected, `saved ${round} times`)
      }
      for (const id of turned) assert.ok(marked.includes(id), `the engine no longer turns control ${id} into a plain text one`)
      console.log(`ok   ${name}   ${JSON.stringify(seen)}   engine: ${JSON.stringify(written)}`)
    } catch (error) { failed++; console.error(`FAIL ${name}   engine: ${JSON.stringify(written)}\n     ` + String(error.message).replace(/\n/g, '\n     ')) }
  }
} finally { await browser.close(); server.close() }
if (failed) { console.error(failed + ' failed'); process.exit(1) }
console.log('all passed')
