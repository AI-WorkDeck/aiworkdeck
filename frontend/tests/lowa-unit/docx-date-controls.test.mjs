// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Words the engine writes where a date control keeps its date are taken out on save (dev-board#2775). The saved side is
// written the way the engine writes it; tests/lowa-e2e/docx-date-controls.mjs runs the engine itself.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, mergeBaselines, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'
import { holdDates, isStandardDate } from '../../src/utils/docxDateControls.js'

const NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"', DAY = '2027-01-01T00:00:00Z'
const BOUND = `<w:dataBinding w:prefixMappings="xmlns:ns0='urn:x'" w:xpath="/ns0:a[1]" w:storeItemID="{1}"/>`
const p = (inner = '') => `<w:p>${inner}</w:p>`, r = text => `<w:r><w:t xml:space="preserve">${text}</w:t></w:r>`
const control = (text, date, { id = 7, more = '' } = {}) => `<w:sdt><w:sdtPr>${id === null ? '' : `<w:id w:val="${id}"/>`}${more}<w:date${date === undefined ? '' : ` w:fullDate="${date}"`}><w:dateFormat w:val="yyyy年M月d日"/><w:lid w:val="zh-CN"/></w:date></w:sdtPr><w:sdtContent>${r(text)}</w:sdtContent></w:sdt>`
function docx(body, parts = {}) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  for (const [name, inner] of Object.entries({ document: `<w:body>${p(body)}</w:body>`, ...parts })) zip.file(`word/${name}.xml`, `<w:x ${NS}>${inner}</w:x>`)
  return zip.generateAsync({ type: 'uint8array' })
}
const part = async (bytes, name = 'document') => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
async function save(opened, exported, baseline) {
  const result = await guardDocxExport({ success: true, bytes: exported, size: exported.length }, { baseline: baseline === undefined ? await readDocxBaseline(opened) : baseline, log(words) { if (!/Keeping carried/.test(words)) throw new Error(words) } })
  assert.equal(result.success, true)
  assert.equal(result.size, result.bytes.length)
  return result.bytes
}
/** Opened with `before`, written by the engine as `after`: the document as saved must be `expected`. */
async function becomes(before, after, expected, words) {
  assert.equal(await part(await save(await docx(before), await docx(after))), await part(await docx(expected)), words)
}

for (const text of ['待定', '2027年  月  日', 'Week #', '&lt;日期&gt; &quot;x&quot;']) for (const more of ['', BOUND]) {
  test(`words are no date: ${text}${more && ', bound'}`, async () => {
    const written = text + (more && 'T00:00:00Z')
    await becomes(control(text, undefined, { more }), control(text, written, { more }), control(text, undefined, { more }))
    await becomes(control(text, DAY, { more }), control(text, written, { more }), control(text, DAY, { more }), 'the date it had comes back')
  })
}

test('a control the user changed does not get its old date back', async () => {
  await becomes(control('2027年1月1日', DAY), control('待定', '待定'), control('待定'))
  await becomes(control('待定', DAY), control('待定，另行通知', '待定，另行通知'), control('待定，另行通知'))
})

test('a control that may be another one gets nothing', async () => {
  const two = (a, b) => control('待定', a) + control('待定', b)
  await becomes(two(DAY, '2028-01-01T00:00:00Z'), two('待定', '待定'), two(), 'one id twice')
  await becomes(control('待定', DAY), two('待定', '待定'), two(), 'copied by the user')
  await becomes(control('待定', DAY, { id: null }), control('待定', '待定', { id: null }), control('待定', undefined, { id: null }), 'no id')
  await becomes(control('待定', DAY, { id: 8 }), control('待定', '待定'), control('待定'), 'an id it did not have')
  await becomes(control('待定', '待定'), control('待定', '待定'), control('待定'), 'broken in the opened file')
})

test('a standard date is left alone, and so is a file without a broken one: the very same bytes', async () => {
  for (const [before, after] of [[control('2027年1月1日', DAY), control('2027年1月1日', DAY)], [control('2027年1月1日', DAY), control('2027年3月5日', '2027-03-05T00:00:00Z')], [control('待定'), control('待定')], [r('w:date w:fullDate="待定"'), r('w:date w:fullDate="待定"')]]) {
    const exported = await docx(after)
    assert.equal(await save(await docx(before), exported), exported)
  }
})

test('several controls, one inside another, in headers and notes', async () => {
  const inner = date => `<w:sdt><w:sdtPr><w:id w:val="1"/></w:sdtPr><w:sdtContent>${r('签署：')}${control('待定', date)}</w:sdtContent></w:sdt>${control('2027年1月1日', DAY, { id: 9 })}${control('未定', date && '未定', { id: 10 })}`
  await becomes(inner(), inner('待定'), inner())
  const parts = date => ({ header1: p(control('待定', date)), footnotes: `<w:footnote w:id="7">${p(control('未定', date, { id: 11 }))}</w:footnote>` })
  const saved = await save(await docx('', parts(DAY)), await docx('', parts('待定')))
  for (const name of ['header1', 'footnotes']) assert.equal(await part(saved, name), await part(await docx('', parts(DAY)), name))
})

test('without a baseline, or with two that differ, the words still go and no date is guessed', async () => {
  const opened = await docx(control('待定', DAY)), other = await docx(control('待定', '2028-01-01T00:00:00Z')), exported = await docx(control('待定', '待定')), plain = await part(await docx(control('待定')))
  assert.equal(await part(await save(opened, exported, null)), plain)
  assert.equal(await part(await save(opened, exported, mergeBaselines([await readDocxBaseline(opened), await readDocxBaseline(other)]))), plain)
})

test('what counts as a standard date; the same list as in DocxPlacementGuardTest', () => {
  for (const good of [DAY, '2028-02-29T23:59:59.5+08:00', '2027-01-01T00:00:00', '1899-12-30T00:00:00Z']) assert.equal(isStandardDate(good), true, good)
  for (const bad of ['待定', '2027年  月  日', 'Week #', '   2012./2013.T00:00:00Z', '2027-02-30T00:00:00Z', '2027-13-01T00:00:00Z', '2027-01-01', '0000-01-01T00:00:00Z', '']) assert.equal(isStandardDate(bad), false, bad)
})

const STORE = '{55AF091B-3C7A-41E3-B477-F2FDAA23CFDA}', DATA = `<w:dataBinding w:prefixMappings="xmlns:ns0='urn:c'" w:xpath="/ns0:合同[1]/ns0:日期[2]" w:storeItemID="${STORE}"/>`
/** A file with data that controls are bound to. Word may give the two parts of an item different numbers. */
async function withData(body, item, { rels = true } = {}) {
  const zip = await JSZip.loadAsync(await docx(body))
  zip.file('[Content_Types].xml', '<Types><Override PartName="/word/document.xml" ContentType="x"/><Override PartName="/customXml/itemProps1.xml" ContentType="application/vnd.openxmlformats-officedocument.customXmlProperties+xml"/></Types>')
  zip.file(`customXml/item${rels ? 3 : 1}.xml`, item)
  zip.file('customXml/itemProps1.xml', `<ds:datastoreItem ds:itemID="${STORE.toLowerCase()}"/>`)
  if (rels) zip.file('word/_rels/document.xml.rels', '<Relationships><Relationship Id="rId1" Target="../customXml/item3.xml"/></Relationships>')
  if (rels) zip.file('customXml/_rels/item3.xml.rels', '<Relationships><Relationship Id="rId1" Target="itemProps1.xml"/></Relationships>')
  return zip.generateAsync({ type: 'uint8array' })
}
const item = (date, other = '<c:日期>别的</c:日期><c:附件><c:日期/><c:日期>附件</c:日期></c:附件>') => `<?xml version="1.0"?><c:合同 xmlns:c="urn:c" c:说明="a>b">${other}${date}</c:合同>`, data = text => item(`<c:日期>${text}</c:日期>`)
const itemOf = async (bytes, number = 3) => (await JSZip.loadAsync(bytes)).file(`customXml/item${number}.xml`).async('string')

test('data that is no date is left empty for the engine, and nothing else changes', async () => {
  for (const text of ['待定', '2027年  月  日', '2027年1月1日', 'Week &quot;1&quot;', '2027-02-30T00:00:00Z']) {
    const opened = await withData(control(text, undefined, { more: DATA }), data(text.replace('  ', ' '))), held = await holdDates(opened)
    assert.equal(await itemOf(held), data(''), text)
    assert.equal(await part(held), await part(opened))
  }
  const controls = more => control('待定', undefined, { more: DATA }) + control('待定', undefined, { id: 8, more: DATA }) + more
  assert.equal(await itemOf(await holdDates(await withData(controls(''), data('待定'), { rels: false })), 1), data(''), 'two that say the same')
})

test('what the engine reads rightly, and what Word would show another way, is opened as it is: the very same bytes', async () => {
  const text = `<w:sdt><w:sdtPr><w:id w:val="8"/>${DATA}<w:text/></w:sdtPr><w:sdtContent>${r('待定')}</w:sdtContent></w:sdt>`, one = control('待定', undefined, { more: DATA })
  for (const [words, body, stored] of [
    ['a date', control('2027年1月1日', DAY, { more: DATA }), data('2027-01-01T00:00:00')], ['no data', one, data('')], ['no data at all', one, item('<c:日期/>')],
    ['other words', control('单击选择日期', undefined, { more: DATA }), data('待定')], ['a text control bound to it too', one + text, data('待定')], ['not there', one, item('')],
    ['a path we do not follow', control('待定', undefined, { more: DATA.replace('/ns0:日期[2]', '/@日期') }), data('待定')], ['a comment in it', one, data('待定<!-- -->')], ['elements in it', one, data('待定<c:x/>')],
    ['a prompt', control('待定', undefined, { more: DATA + '<w:showingPlcHdr/>' }), data('待定')], ['another store', control('待定', undefined, { more: DATA.replace('{55', '{56') }), data('待定')], ['not bound', control('待定'), data('待定')], ['bound, no date control', text, data('待定')],
  ]) {
    const opened = await withData(body, stored)
    assert.equal(await holdDates(opened), opened, words)
  }
  const other = await docx(control('待定'))
  assert.equal(await holdDates(other), other)
})

test('data the engine left empty gets the words of its control on save', async () => {
  const opened = await withData(control('待定', undefined, { more: DATA }), data('待定'))
  for (const empty of [data(''), item('<c:日期/>')]) for (const words of ['待定', '另行通知 $&amp;']) {
    assert.equal(await itemOf(await save(opened, await withData(control(words, undefined, { more: DATA }), empty))), data(words))
  }
  // Typed over with changes tracked: the engine writes the deleted words into the data too.
  const tracked = control('', undefined, { more: DATA }).replace(r(''), () => `<w:del w:id="0"><w:r><w:delText>待定</w:delText></w:r></w:del><w:ins w:id="1">${r('另行通知')}</w:ins>`)
  assert.equal(await itemOf(await save(opened, await withData(tracked, data('待定另行通知')))), data('另行通知'), 'tracked')
  const asked = await withData(control('单击选择日期', undefined, { more: DATA + '<w:showingPlcHdr/>' }), data('')), kept = await withData(control('待定', undefined, { more: DATA }), data('另行通知'))
  assert.equal(await save(opened, asked), asked, 'a prompt is no data')
  assert.equal(await save(opened, kept), kept, 'data the engine wrote')
})
