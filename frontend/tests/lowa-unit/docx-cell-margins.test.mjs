// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Tables without cell margins do not get Writer's on save (dev-board#3197). The saved side of each case is written the
// way the engine writes it; tests/lowa-e2e/docx-cell-margins.mjs runs the engine itself.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import JSZip from 'jszip'
import { guardDocxExport, mergeBaselines, readDocxBaseline } from '../../src/utils/docxSaveGuard.js'

const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const margins = (start = 108, end = start, top = 0, bottom = 0) => `<w:tblCellMar><w:top w:w="${top}" w:type="dxa"/><w:start w:w="${start}" w:type="dxa"/><w:bottom w:w="${bottom}" w:type="dxa"/><w:end w:w="${end}" w:type="dxa"/></w:tblCellMar>`
const indent = w => `<w:tblInd w:w="${w}" w:type="dxa"/>`
const cell = (text, properties = '') => `<w:tc>${properties && `<w:tcPr>${properties}</w:tcPr>`}<w:p>${text && `<w:r><w:t>${text}</w:t></w:r>`}</w:p></w:tc>`
const PRICES = [['阶段', '价款'], ['第一阶段', '人民币 32,000,000 元'], ['第二阶段', '人民币 8,000,000 元']]
const table = (properties = '', rows = PRICES) => `<w:tbl><w:tblPr><w:tblStyle w:val="TableGrid"/>${properties}</w:tblPr>${rows.map(row => `<w:tr>${row.map(one => one.startsWith('<') ? one : cell(one)).join('')}</w:tr>`).join('')}</w:tbl><w:p/>`
// As the engine writes a table it gave its own margins.
const written = (rows = PRICES, at = 113, by = margins()) => table(`<w:jc w:val="start"/>${indent(at)}<w:tblLayout w:type="fixed"/>${by}`, rows)
const back = (rows = PRICES, at = '') => table(`<w:jc w:val="start"/>${at}<w:tblLayout w:type="fixed"/>`, rows)
const style = (id, inner = '', attributes = '') => `<w:style w:type="table" w:styleId="${id}"${attributes}>${inner}</w:style>`
async function docx(body, { styles = style('TableGrid'), mode, header } = {}) {
  const zip = new JSZip()
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="xml" ContentType="application/xml"/></Types>')
  zip.file('word/document.xml', `<w:document ${W}><w:body>${body}</w:body></w:document>`)
  zip.file('word/styles.xml', `<w:styles ${W}>${styles}</w:styles>`)
  if (mode) zip.file('word/settings.xml', `<w:settings ${W}><w:compat><w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="${mode}"/></w:compat></w:settings>`)
  if (header) zip.file('word/header1.xml', `<w:hdr ${W}>${header}</w:hdr>`)
  return zip.generateAsync({ type: 'uint8array' })
}
const part = async (bytes, name = 'document') => (await JSZip.loadAsync(bytes)).file(`word/${name}.xml`).async('string')
async function save(opened, exported, options) {
  const result = await guardDocxExport({ success: true, bytes: exported }, { log(words) { throw Error(words) }, ...options, baseline: await readDocxBaseline(opened, options) })
  assert.equal(result.success, true)
  return result.bytes
}
const wrap = body => `<w:document ${W}><w:body>${body}</w:body></w:document>`
async function becomes(opened, exported, expected) { assert.equal(await part(await save(opened, exported)), wrap(expected)) }
async function stays(opened, exported) { assert.equal(await save(opened, exported), exported) }

test('a table without cell margins is saved without them, at the place it had', async () => {
  await becomes(await docx(table()), await docx(written()), back())
})
test('its indent comes back too', async () => {
  for (const [was, at] of [[108, 226], [-70, 38], [-324, -214], [0, 0], [200, 200]]) await becomes(await docx(table(indent(was))), await docx(written(PRICES, at)), back(PRICES, indent(was)))
  await becomes(await docx(table(), { mode: 15 }), await docx(written(PRICES, -5)), back())
})
test('a table moved since stays where it was put', async () => {
  await becomes(await docx(table()), await docx(written(PRICES, 713)), back(PRICES, indent(605)))
  await becomes(await docx(table(), { mode: 15 }), await docx(written(PRICES, 600)), back(PRICES, indent(600)))
})
test('an indent that is not in twips comes back as it was, unless the table was moved', async () => {
  for (const own of ['<w:tblInd w:w="0" w:type="nil"/>', '<w:tblInd w:w="500" w:type="nil"/>', '<w:tblInd w:w="0" w:type="auto"/>', '<w:tblInd w:w="0"/>', '<w:tblInd w:type="nil"/>',
    '<w:tblInd w:w="300"/>', '<w:tblInd w:w="250" w:type="pct"/>', '<w:tblInd w:w="5%"/>']) { // Writer reads each as none
    for (const [mode, same, moved] of [[undefined, 113, 1548], [12, 0, 1440], [15, -5, 1440]]) {
      const opened = await docx(table(own), { mode })
      await becomes(opened, await docx(written(PRICES, same)), back(PRICES, own))
      await becomes(opened, await docx(written(PRICES, moved)), back(PRICES, indent(1440)))
    }
  }
})
test('the indent of a row is not that of the table', async () => {
  const row = xml => xml.replace('<w:tr>', `<w:tr><w:tblPrEx>${indent(500)}</w:tblPrEx>`)
  await becomes(await docx(row(table(indent(0))), { mode: 15 }), await docx(row(written(PRICES, -5))), row(back(PRICES, indent(0))))
})
test('margins the file has stay: of the table, a cell, a row, its style, one that is based on, the one of all tables', async () => {
  const own = '<w:tblPr><w:tblCellMar><w:left w:w="108" w:type="dxa"/></w:tblCellMar></w:tblPr>', exported = await docx(written())
  await stays(await docx(table('<w:tblCellMar><w:left w:w="108" w:type="dxa"/><w:right w:w="108" w:type="dxa"/></w:tblCellMar>')), exported)
  await stays(await docx(table('<w:tblCellMar><w:right w:w="108" w:type="dxa"/></w:tblCellMar>')), exported)
  await stays(await docx(table('<w:tblCellMar><w:top w:w="0" w:type="dxa"/></w:tblCellMar>')), exported)
  await stays(await docx(table('', [[cell('阶段', '<w:tcMar><w:left w:w="20" w:type="dxa"/></w:tcMar>'), '价款'], ...PRICES.slice(1)])), exported)
  await stays(await docx(table().replace('<w:tr>', '<w:tr><w:tblPrEx><w:tblCellMar><w:left w:w="20" w:type="dxa"/></w:tblCellMar></w:tblPrEx>')), exported)
  for (const styles of [style('TableGrid', own), style('TableGrid', '<w:basedOn w:val="A"/>') + style('A', '<w:basedOn w:val="B"/>') + style('B', own), style('TableGrid') + style('Normal', own, ' w:default="1"')]) {
    await stays(await docx(table(), { styles }), exported)
  }
})
test('margins chosen since stay, also for one side or one cell', async () => {
  const opened = await docx(table())
  for (const by of [margins(200), margins(0), margins(108, 200), margins(108, 108, 57, 57)]) await stays(opened, await docx(written(PRICES, 113, by)))
  await stays(opened, await docx(written([[cell('阶段', '<w:tcMar><w:start w:w="20" w:type="dxa"/></w:tcMar>'), '价款'], ...PRICES.slice(1)])))
})
test('an edited table is still known: other words, a row more or less', async () => {
  const opened = await docx(table())
  for (const rows of [[['阶段', '价款'], ['第一阶段', '人民币 1 元'], ['第二阶段', '人民币 2 元']], [...PRICES, ['第三阶段', '人民币 5 元']], PRICES.slice(0, 2)]) await becomes(opened, await docx(written(rows)), back(rows))
})
const PARTIES = [['甲方', '某某公司'], ['乙方', '某某某公司']]
test('a new table keeps its margins, and the one of the file is still found', async () => {
  await becomes(await docx(table()), await docx(written(PARTIES) + written()), written(PARTIES) + back())
  await stays(await docx(table()), await docx(written(PARTIES)))
  await stays(await docx(table()), await docx(written([['', ''], ['', '']])))
})
test('a table that shares a few words with a removed one is another table', async () => {
  const sign = [['甲方（盖章）', '乙方（盖章）'], ['', '']], opened = await docx(table('', sign))
  await stays(opened, await docx(written([['甲方（盖章）', '项目名称', '交付物', '金额'], ...['一', '二', '三', '四'].map(n => [n, '项目' + n, '说明' + n, n + '万元'])])))
  await stays(opened, await docx(written([['甲方（盖章）', '丙方（盖章）'], ['', '']]))) // too few words to tell
  await stays(opened, await docx(written([['甲方（盖章）', '乙方（盖章）']])))
  await becomes(opened, await docx(written(sign)), back(sign))
  // More than half of a small one, but few of the many cells of the new one; and the other way round.
  const big = [...PRICES, ...Array.from({ length: 8 }, (_, i) => ['新项' + i, '新价' + i])]
  await stays(await docx(table()), await docx(written(big)))
  await stays(await docx(table('', big)), await docx(written()))
})
test('a table with margins keeps them when it takes words of a removed one, or looks just like it', async () => {
  const sign = [['甲方', '乙方'], ['', '']]
  for (const [was, now] of [[[['旧栏一', '旧栏二']], [['甲方', '新内容']]], [[['甲方', '丙方'], ['', '']], sign]]) await stays(await docx(table('', sign) + table(margins(), was)), await docx(written(now)))
  const other = [['产品', '数量'], ['电脑', '10 台']]
  await becomes(await docx(table() + table(margins(), other)), await docx(written() + written([...other, PRICES[0]])), back() + written([...other, PRICES[0]]))
})
test('tables that cannot be told apart come back only if none was added or removed', async () => {
  const two = await docx(table() + table()), three = written() + written() + written()
  await becomes(two, await docx(written() + written()), back() + back())
  await stays(two, await docx(three))
  await stays(two, await docx(written()))
  await stays(await docx(table()), await docx(written() + written())) // copied
  await stays(await docx(table() + table(margins())), await docx(written() + written())) // one of them has margins
})
test('empty tables are known by their rows and cells', async () => {
  const blank = [['', ''], ['', '']], other = [['', '', '']]
  await becomes(await docx(table('', blank) + table('', other)), await docx(written(blank) + written(other)), back(blank) + back(other))
  await stays(await docx(table('', blank)), await docx(written([['', '']])))
})
test('thousands of tables, alike or not, hold up no save', async () => {
  const many = make => Array.from({ length: 3000 }, (_, i) => make(i)).join(''), rows = i => [['序号', '金额', '备注'], ['第' + i + '项', i + ' 元', '无']]
  const opened = await docx(many(i => table('', rows(i % 2 ? i : 0)))), exported = await docx(many(i => written(rows(i % 2 ? i : 0))))
  const baseline = await readDocxBaseline(opened, { budgetMs: Infinity }), { cellRestorer } = await import('../../src/utils/docxCellMargins.js')
  const xml = await part(exported), restore = await cellRestorer(await JSZip.loadAsync(exported), baseline), start = performance.now()
  const saved = restore('word/document.xml', xml)
  assert.ok(performance.now() - start < 3000, 'took ' + (performance.now() - start))
  assert.equal(saved, wrap(many(i => back(rows(i % 2 ? i : 0)))))
})
test('thousands of edited tables with the same headings: too many to tell, and no save waits for it', async () => {
  const many = make => Array.from({ length: 3000 }, (_, i) => make(i)).join(''), rows = (i, price) => [['序号', '金额', '备注'], ['第' + i + '项', price, '无']]
  const opened = await docx(many(i => table('', rows(i, i + ' 元')))), xml = wrap(many(i => written(rows(i, i + ' 万元'))))
  const baseline = await readDocxBaseline(opened, { budgetMs: Infinity }), { cellRestorer } = await import('../../src/utils/docxCellMargins.js')
  const restore = await cellRestorer(await JSZip.loadAsync(opened), baseline), start = performance.now()
  assert.equal(restore('word/document.xml', xml), xml)
  assert.ok(performance.now() - start < 3000, 'took ' + (performance.now() - start))
})
test('a save reads the document once to put margins back, and no other part', async () => {
  const opened = await docx(table(), { header: '<w:p/>' }), exported = await docx(written(), { header: '<w:p/>' }), baseline = await readDocxBaseline(opened), read = []
  const file = Object.getPrototypeOf(Object.values((await JSZip.loadAsync(opened)).files)[0]), own = file.async
  file.async = function (...rest) { read.push(this.name); return own.apply(this, rest) }
  try { await guardDocxExport({ success: true, bytes: exported }, { baseline, log() {} }) } finally { file.async = own }
  // The styles are read first to put margins back; what comes before looks for empty pictures and field codes.
  assert.deepEqual(read.slice(read.indexOf('word/styles.xml')), ['word/styles.xml', 'word/document.xml'])
})
test('a table inside a cell is one of its own', async () => {
  const nest = inner => [['外层', `<w:tc><w:p><w:r><w:t>说明</w:t></w:r></w:p>${inner}</w:tc>`]]
  await becomes(await docx(table('', nest(table()))), await docx(written(nest(written()))), back(nest(back())))
  await becomes(await docx(table('', nest(table(margins())))), await docx(written(nest(written()))), back(nest(written())))
})
test('words with signs that XML writes otherwise, and deleted words, count the same', async () => {
  const rows = [['A&amp;B &lt;1&gt;', '<w:tc><w:p><w:del w:id="1" w:author="甲"><w:r><w:delText>原价</w:delText></w:r></w:del></w:p></w:tc>'], ['&quot;甲&quot;', '乙']]
  const same = [['A&#38;B &#60;1&#62;', rows[0][1]], ['"甲"', '乙']]
  await becomes(await docx(table('', same)), await docx(written(rows)), back(rows))
})
test('saved again and again, and opened again, it is the same', async () => {
  const opened = await docx(table()), first = await save(opened, await docx(written()))
  assert.equal(await part(await save(opened, await docx(written()))), await part(first))
  assert.equal(await save(opened, first), first)
  await becomes(first, await docx(written()), back())
})
test('page number formats and margins come back together', async () => {
  const section = format => `<w:sectPr><w:pgNumType w:fmt="${format}"/></w:sectPr>`
  await becomes(await docx(table() + section('numberInDash')), await docx(written() + section('decimal')), back() + section('numberInDash'))
})
test('tables of a header stay as saved; so does a file whose tables have margins', async () => {
  const opened = await docx('<w:p/>', { header: table() }), exported = await docx('<w:p/>', { header: written() })
  await stays(opened, exported)
  assert.equal((await readDocxBaseline(opened)).size, 0)
  assert.equal((await readDocxBaseline(await docx(table(margins())))).size, 0)
})
test('past the time limit of the opening it still works', async () => {
  const baseline = await readDocxBaseline(await docx(table()), { budgetMs: -1, log() {} })
  assert.equal(baseline.unread, true)
  const saved = await guardDocxExport({ success: true, bytes: await docx(written()) }, { baseline, log() {} })
  assert.equal(await part(saved.bytes), wrap(back()))
})
test('a comparison or merge of different files keeps what was saved', async () => {
  const one = await readDocxBaseline(await docx(table())), other = await readDocxBaseline(await docx(table('', PARTIES)))
  assert.equal(mergeBaselines([one, other]).size, 0)
  assert.deepEqual(mergeBaselines([one, new Set(one)]), one)
})
test('margins that cannot be put back stop no save', async () => {
  const exported = await docx(written())
  for (const name of ['cells\0{', 'cells\0{"tables":[{}]}']) assert.equal((await guardDocxExport({ success: true, bytes: exported }, { baseline: new Set([name]), log() {} })).bytes, exported)
})
