// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// utils/docxGridGaps.js through the relay, without an engine: table rows that start or end short of the table's edge are
// written out as rows with extra empty cells, and such a save is refused with a copy. The files are made up; what the
// engine makes of them is copied from real exports.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { withEngineShape } from '../../src/utils/docxEngineShape.js'
import { readZipEntryText } from '../../src/utils/docxAppProps.js'
import { docx } from '../lowa-e2e/fixtures/untouched-text-docx.mjs'

const p = text => `<w:p><w:r><w:t>${text}</w:t></w:r></w:p>`
const cell = (inner, width = 2000) => `<w:tc><w:tcPr><w:tcW w:w="${width}" w:type="dxa"/></w:tcPr>${inner}</w:tc>`
const row = (cells, properties = '') => `<w:tr>${properties && `<w:trPr>${properties}</w:trPr>`}${cells}</w:tr>`
const table = (...rows) => `<w:tbl><w:tblPr/><w:tblGrid><w:gridCol w:w="20"/><w:gridCol w:w="2000"/><w:gridCol w:w="2000"/></w:tblGrid>${rows.join('')}</w:tbl>`
const EMPTY = '<w:tc><w:tcPr><w:tcW w:w="20" w:type="dxa"/><w:tcBorders></w:tcBorders></w:tcPr><w:p><w:pPr><w:spacing w:before="0" w:after="200"/><w:rPr></w:rPr></w:pPr><w:r><w:rPr></w:rPr></w:r></w:p></w:tc>'
const BEFORE = '<w:gridBefore w:val="1"/><w:wBefore w:w="20" w:type="dxa"/>', AFTER = '<w:gridAfter w:val="1"/><w:wAfter w:w="2000" w:type="dxa"/>'

/** What the engine does to such rows: the gap is gone, and empty cells stand in for it. */
const asEngine = xml => xml.replace(/<w:tr><w:trPr>([^]*?)<\/w:trPr>([^]*?)<\/w:tr>/g, (all, properties, cells) =>
  '<w:tr><w:trPr></w:trPr>' + (properties.includes('gridBefore') ? EMPTY : '') + cells + (properties.includes('gridAfter') ? EMPTY : '') + '</w:tr>')

/** Opens `body`, and saves what `edit` makes of the engine's version of it, `times` times over. */
async function save(body, { edit = xml => xml, engine = asEngine, header, times = 1 } = {}) {
  let opened
  const file = await docx(body, header && { headers: { header1: header } })
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'load_document') { opened = params.bytes; return { success: true, same: params.bytes === file } }
    const xml = await readZipEntryText(opened, 'word/document.xml'), inner = xml.slice(xml.indexOf('<w:body>') + 8, xml.lastIndexOf('<w:sectPr'))
    const head = header && await readZipEntryText(opened, 'word/header1.xml')
    const made = edit(engine(inner))
    return { success: true, bytes: await docx(made, header && { headers: { header1: engine(head.slice(head.indexOf('>', head.indexOf('<w:hdr')) + 1, head.lastIndexOf('</w:hdr>'))) } }) }
  } })
  const results = [], { same } = await relay.executeCommand('load_document', { bytes: file })
  for (let i = 0; i < times; i++) results.push(await relay.executeCommand('export_document'))
  return Object.assign(results.at(-1), { same, results })
}
const xmlOf = bytes => readZipEntryText(new Uint8Array(bytes), 'word/document.xml')
async function kept(result) {
  assert.equal(result.success, false)
  assert.equal(result.code, 'DOCX_INVALID_XML')
  assert.ok(result.copy?.byteLength || result.copy?.length)
  assert.doesNotMatch(await xmlOf(result.copy), /_awd/)
}
async function saved(result) {
  assert.equal(result.success, true)
  assert.doesNotMatch(await xmlOf(result.bytes), /_awd/)
}
const FULL = row(cell(p('甲')) + cell(p('乙')) + cell(p('丙'))), AT_END = row(cell(p('一')) + cell(p('二')), AFTER), AT_START = row(cell(p('表头')), BEFORE)

test('a row that loses its gap at the start or the end is kept as a copy, in every save', async () => {
  for (const file of [table(AT_END, FULL), table(AT_START, FULL), table(row(cell(p('中')), BEFORE + AFTER))]) {
    const { results } = await save(p('前') + file + p('后'), { times: 3 })
    for (const result of results) await kept(result)
  }
})

test('a gap the engine takes into the cell beside it, without an empty cell, is lost as well', async () => {
  await kept(await save(table(FULL, AT_START), { engine: xml => xml.replace(BEFORE, '') }))
})

test('typing in the row, adding rows around it or a tracked deletion of it leaves it lost', async () => {
  const file = table(AT_END, FULL)
  await kept(await save(file, { edit: xml => xml.replace('>一<', '>改过的字<') }))
  await kept(await save(file, { edit: xml => xml.replace(EMPTY, EMPTY.replace('<w:rPr></w:rPr></w:r>', '<w:t>填了字</w:t></w:r>')) }))
  await kept(await save(file, { edit: xml => xml.replace('<w:tr>', FULL + '<w:tr>') }))
  await kept(await save(file, { edit: xml => xml.replace('<w:trPr>', '<w:trPr><w:del w:id="5" w:author="A" w:date="2026-01-01T00:00:00Z"/>') }))
})

test('a deleted row or table is not missed, whatever else is there', async () => {
  const file = p('前') + table(AT_END, FULL) + p('后')
  await saved(await save(file, { edit: xml => xml.replace(/<w:tr>(?:(?!<\/w:tr>)[^])*<\/w:tr>/, '') }))
  await saved(await save(file, { edit: xml => xml.replace(/<w:tbl>[^]*<\/w:tbl>/, '') }))
  await saved(await save(file, { edit: xml => xml.replace(/<w:tbl>[^]*<\/w:tbl>/, table(FULL, row(EMPTY + cell(p('新表'))))) }))
})

test('nested tables: only the row that had the gap counts', async () => {
  const outer = inner => table(row(cell(inner + p('')) + cell(p('外')) + cell(p('外'))))
  await kept(await save(outer(table(AT_END, FULL))))
  await saved(await save(outer(table(AT_END, FULL)), { edit: xml => xml.replace(/(<w:tc>(?:(?!<w:tbl>)[^])*)<w:tbl>[^]*?<\/w:tbl>/, '$1') }))
})

test('a header is looked at too', async () => {
  await kept(await save(p('正文'), { header: table(AT_END, FULL) }))
})

test('a gap that comes through is saved, and a file without one passes as the same object', async () => {
  const through = await save(table(AT_END, AT_START), { engine: xml => xml })
  await saved(through)
  assert.equal(through.same, false)
  for (const file of [table(FULL), table(row(cell('<w:p/>') + cell(p('二')), '<w:gridAfter w:val="0"/>')), p('没有表格')]) {
    const result = await save(file, { engine: xml => xml })
    await saved(result)
    assert.equal(result.same, true)
  }
})

test('the file a document is compared with does not hold its saves back', async () => {
  const plain = await docx(table(FULL)), older = await docx(table(AT_END, FULL))
  let base
  const relay = withEngineShape({ dispose() {}, async executeCommand(action, params) {
    if (action === 'compare_document') base = params.baseBytes
    return action === 'export_document' ? { success: true, bytes: await docx(asEngine((xml => xml.slice(xml.indexOf('<w:tbl>'), xml.indexOf('</w:tbl>') + 8))(await xmlOf(base)))) } : { success: true }
  } })
  await relay.executeCommand('load_document', { bytes: plain })
  await relay.executeCommand('compare_document', { baseBytes: older })
  await saved(await relay.executeCommand('export_document'))
})
