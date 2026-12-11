#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2255: doc_get_document_text must show tables where they sit. Before, it returned body paragraphs only, so a
// correctly written table was invisible and the model spent rounds "repairing" it. Real engine, real fixture.
//   - tables do not take paragraph numbers (paragraph indices are a contract for every write tool);
//   - each table in the page comes as a marker: beforeParagraph (the paragraph right after it), name, size, first row
//     (capped) and a doc_table_read hint; no full table text (lead 12-11: cost on table-heavy docs);
//   - pages split tables without duplicates.
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const here = path.dirname(fileURLToPath(import.meta.url))
preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
try {
  const page = await openEditor(browser)
  const exec = (a, p = {}) => page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), a, p)
  const ok = async (a, p) => { const r = await exec(a, p); assert.ok(r && r.success !== false, a + ': ' + JSON.stringify(r).slice(0, 300)); return r }
  const fixture = Array.from(readFileSync(path.join(here, 'fixtures/flexmark-table.docx')))
  await ok('load_document', { name: 'flexmark-table.docx', bytes: fixture })

  // 1. Whole document: one table, placed right before 「表后总结。」, as a marker; no cell text leaks into paragraphs.
  for (const agent of [false, true]) {
    const r = await ok('get_document_text', agent ? { __agent: true } : {})
    const texts = r.paragraphs.map(x => x.text)
    const after = texts.indexOf('表后总结。')
    assert.ok(after > 0, 'paragraph after the table is present: ' + JSON.stringify(texts))
    assert.ok(!texts.some(t => t.includes('任务1')), 'table cells must not become paragraphs')
    r.paragraphs.forEach((x, i) => assert.equal(x.index, i, 'paragraph indices stay contiguous'))
    assert.equal(r.tables?.length, 1, 'one table listed: ' + JSON.stringify(r.tables))
    const t = r.tables[0]
    assert.equal(t.beforeParagraph, after)
    assert.ok(t.tableName)
    assert.equal(t.rows, 6); assert.equal(t.cols, 3)
    assert.equal(t.firstRow, '事项 | 负责方 | 期限')
    assert.equal(t.text, undefined, 'marker only, no table text')
    assert.match(t.more, /^doc_table_read\(tableName=".+"\)$/)
    console.log('PASS whole doc' + (agent ? ' (__agent)' : ''), 'table before', after)
  }

  // 2. Paging: the table belongs to the page that holds beforeParagraph, never to two pages.
  const all = await ok('get_document_text', {})
  const k = all.tables[0].beforeParagraph
  const first = await ok('get_document_text', { startParagraph: 0, maxParagraphs: k })
  assert.ok(first.truncated && first.nextStartParagraph === k)
  assert.equal(first.tables, undefined, 'page ending before the table does not list it')
  const second = await ok('get_document_text', { startParagraph: k })
  assert.equal(second.tables?.length, 1, 'page starting at beforeParagraph lists it')
  const later = await ok('get_document_text', { startParagraph: k + 1 })
  assert.equal(later.tables, undefined, 'later page does not repeat it')
  console.log('PASS paging')

  // 3. A big table at the very start (cursor is at the start after load): still a small marker, long first row capped.
  const big = [['序号', '证据名称（买卖合同、送货单、收货单、对账单、增值税发票、催款函及其送达凭证）', '证明目的（原告已交付全部货物、被告已验收且未提异议并确认欠款金额、原告已履行催告义务）']]
  for (let i = 1; i < 120; i++) big.push([String(i), '证据材料第' + i + '份（合同、送货单、对账单）', '证明被告收到货物并确认欠款金额第' + i + '项'])
  await ok('insert_table', { rows: big })
  const r3 = await ok('get_document_text', {})
  assert.equal(r3.tables?.length, 2, JSON.stringify(r3.tables?.map(t => t.tableName)))
  const bt = r3.tables.find(t => t.rows === 120)
  assert.ok(bt, 'big table listed')
  assert.ok(bt.firstRow.endsWith('…') && bt.firstRow.length <= 81, 'first row capped: ' + bt.firstRow)
  assert.ok(JSON.stringify(bt).length < 300, 'marker stays small: ' + JSON.stringify(bt).length)
  assert.match(bt.more, /^doc_table_read\(tableName=".+"\)$/)
  assert.equal(r3.paragraphs.filter(x => x.text.includes('证据材料第')).length, 0, 'big table cells are not paragraphs')
  console.log('PASS big table marker', JSON.stringify(bt).length, 'chars, before', bt.beforeParagraph)

  // 4. A table at the very end of the document (E review 12-11): listed once, on the last page only. Writer keeps a
  //    paragraph after a body-final table, so beforeParagraph is the last paragraph or (when that paragraph is not
  //    indexed) the total; either way the last page lists it and an earlier truncated page does not.
  await ok('goto', { type: 'end' })
  await ok('insert_table', { rows: [['末表甲', '末表乙'], ['1', '2']] })
  const r4 = await ok('get_document_text', {})
  const total = r4.paragraphs.length
  const et = r4.tables.find(t => t.firstRow === '末表甲 | 末表乙')
  assert.ok(et, 'end table listed: ' + JSON.stringify(r4.tables))
  assert.equal(r4.tables.length, 3)
  assert.ok(et.beforeParagraph >= total - 1 && et.beforeParagraph <= total, 'end table at the end: ' + et.beforeParagraph + ' of ' + total)
  const lastStart = Math.max(0, et.beforeParagraph === total ? total - 1 : et.beforeParagraph)
  const last = await ok('get_document_text', { startParagraph: lastStart })
  assert.ok(!last.truncated)
  assert.ok((last.tables || []).some(t => t.tableName === et.tableName), 'last page lists the end table')
  const head = await ok('get_document_text', { startParagraph: 0, maxParagraphs: Math.max(1, lastStart) })
  assert.ok(head.truncated, 'head page is truncated')
  assert.ok(!(head.tables || []).some(t => t.tableName === et.tableName), 'truncated earlier page does not list the end table')
  console.log('PASS end-of-document table, before', et.beforeParagraph, 'of', total)
} finally {
  await browser.close(); server.close()
}
console.log('doc-read-tables: all pass')
