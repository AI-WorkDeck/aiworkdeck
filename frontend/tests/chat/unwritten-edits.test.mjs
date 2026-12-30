// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI 要改、却没写进文件的那几处：摘要、文件卡和明细都按这里数，不能算进「已执行 N 项操作」。
import test from 'node:test'
import assert from 'node:assert/strict'
import { editProblem, editTargetStart, unwrittenEdits } from '../../src/utils/executionErrors.js'

const MISSING = '{"error":"这一步没有写入文档","code":"EDITOR_NOT_EXECUTED","retryable":true}'
const UNKNOWN = '{"error":"没有收到结果","code":"EDITOR_RESULT_TIMEOUT","outcomeUnknown":true}'
const step = (code, status, output = '') => ({ type: 'tool', code, status, output })
const kinds = (...items) => unwrittenEdits([{ items }]).map(e => e.kind)

test('Word, Excel and PPT edits: known not written, and not known', () => {
  for (const name of ['doc_find_replace', 'sheet_write_cells', 'slide_replace_text']) {
    assert.equal(editProblem(step(`${name}({})`, 'error', MISSING)), 'missing', name)
    assert.equal(editProblem(step(`${name}({})`, 'error', UNKNOWN)), 'unknown', name)
    assert.equal(editProblem(step(`${name}({})`, 'success', 'ok')), null, name)
  }
  assert.equal(editProblem(step('doc_find_replace({})', 'error', '{"error":"找不到这段文字"}')), null)
})

test('reading, opening and exporting are not edits', () => {
  for (const name of ['doc_get_document_text', 'doc_open_file', 'doc_export_pdf', 'sheet_read_range', 'web_search']) {
    assert.equal(editProblem(step(`${name}({})`, 'error', MISSING)), null, name)
  }
})

test('the step shows how the text it was about begins', () => {
  assert.equal(editTargetStart(step('doc_find_replace({"searchText":"付款期限为10日","replaceText":"付款期限为30日"})', 'error')), '付款期限为10日')
  assert.equal(editTargetStart(step('doc_find_replace({"searchText":"甲方应当在收到乙方书面通知之日起十日内付清全部款项"})', 'error')), '甲方应当在收到乙方书面通知之日起…')
  assert.equal(editTargetStart(step('doc_accept_all_changes({})', 'error')), '')
})

test('a change made later in the same turn no longer counts', () => {
  const lost = step('doc_find_replace({"searchText":"第三条"})', 'error', MISSING)
  assert.deepEqual(kinds(lost), ['missing'])
  assert.deepEqual(kinds(lost, step(lost.code, 'success')), [])
  assert.deepEqual(kinds(lost, step('doc_replace_text({"text":"第三条"})', 'success')), [])
  assert.deepEqual(kinds(lost, step('doc_find_replace({"searchText":"第四条"})', 'success')), ['missing'])
  assert.deepEqual(kinds(lost, step('doc_find_text({"text":"第三条"})', 'success')), ['missing'])
  assert.deepEqual(kinds(step(lost.code, 'success'), lost), ['missing'])
})

test('each one is tied to the file it was meant for', () => {
  const found = unwrittenEdits([
    { items: [step('doc_open_file({"fileId":7})', 'success'), step('doc_find_replace({"searchText":"甲"})', 'error', MISSING)] },
    { items: [step('doc_open_file({"fileId":8})', 'success'), step('doc_find_replace({"searchText":"乙"})', 'error', UNKNOWN)] },
  ])
  assert.deepEqual(found.map(e => [e.kind, e.fileId]), [['missing', '7'], ['unknown', '8']])
})
