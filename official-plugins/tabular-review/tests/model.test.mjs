// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 纯逻辑：SHA-256、运行范围（锁定格进 skip）、文件与格子归类、条款位置、旧版迁移、docx 写出。
import test from 'node:test'
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const M = require('../web/table-model.js')
const DOCX = require('../web/docx.js')
const t = (k, p) => k + (p ? JSON.stringify(p) : '')

test('sha256Hex 与 node:crypto 一致（空串、ASCII、中文、表情、跨块长度）', () => {
  const samples = ['', 'abc', '控制权变更 “引号”', '😀'.repeat(40), 'x'.repeat(55), 'y'.repeat(56), 'z'.repeat(64), '中'.repeat(1000)]
  samples.forEach((s) => assert.equal(M.sha256Hex(s), createHash('sha256').update(s, 'utf8').digest('hex')))
})

function ctxOf({ rows, cols, cells, rv, files, runFiles, run }) {
  return {
    rows, cols, cells: new Map(Object.entries(cells || {})), rv: new Map(Object.entries(rv || {})),
    files: new Map((files || rows.map((r) => ({ id: r.fileId, path: 'a/' + r.fileId + '.docx', name: r.fileId + '.docx' }))).map((f) => [f.id, f])),
    runFiles: new Map(Object.entries(runFiles || {})), run: run || null
  }
}
const cols = [{ id: 'a', title: 'A', prompt: 'pa', type: 'text' }, { id: 'b', title: 'B', prompt: 'pb', type: 'yesno' }, { id: 'c', title: 'C', prompt: 'pc', type: 'date' }]
const done = (f, c, extra) => Object.assign({ fileId: f, columnId: c, status: 'done', basis: 'clause', verified: true, value: { type: 'text', text: 'v' }, quotes: [], promptHash: cols.find((x) => x.id === c) ? M.promptHash(cols.find((x) => x.id === c)) : null }, extra || {})

test('邮件和图片进入读取范围，标准变更使确认失效并进入待重跑', () => {
  for (const ext of ['eml', 'msg', 'png', 'jpg', 'jpeg', 'tif', 'tiff', 'webp']) assert.equal(M.isReadable('test.' + ext), true)
  const rows = [{ fileId: '1', order: 0 }]
  const cell = done('1', 'a', { status: 'stale_playbook', playbookContentHash: 'old' })
  const ctx = ctxOf({ rows, cols: [cols[0]], cells: { '1:a': cell }, rv: { '1:a': { state: 'confirmed', aiHash: M.answerHash(cell) } } })
  const info = M.cellInfo(rows[0], cols[0], ctx, t)
  assert.equal(info.reconfirm, true)
  assert.equal(info.cat, 'stale')
  assert.deepEqual(M.runPlan(M.pendingTargets(ctx, t), ctx).files, ['1'])
  assert.notEqual(M.answerHash(cell), M.answerHash({ ...cell, playbookContentHash: 'new' }))
})

test('runPlan：锁定格永远进 skip，读不了的文件不进 files，超限点名', () => {
  const rows = [{ fileId: '1', order: 0 }, { fileId: '2', order: 1 }]
  const ctx = ctxOf({ rows, cols, rv: { '2:b': { state: 'confirmed' } } })
  const plan = M.runPlan([['1', 'a'], ['1', 'b'], ['2', 'a'], ['2', 'b']], ctx)
  assert.deepEqual(plan.files, ['1', '2'])
  assert.deepEqual(plan.columns.map((c) => c.id), ['a', 'b'])
  assert.deepEqual(plan.skip, [['2', 'b']])
  assert.equal(plan.cells, 3)
  assert.deepEqual(plan.columns[0], { id: 'a', title: 'A', prompt: 'pa', type: 'text' }, '发给宿主的列只带原值字段')
  const many = Array.from({ length: 2501 }, (_, i) => [String(i), 'a'])
  assert.equal(M.runPlan(many, ctxOf({ rows: many.map(([f], i) => ({ fileId: f, order: i })), cols })).over, 'files')
})

test('pendingTargets：问题改过的与从没跑过的；锁定与读不了的不算', () => {
  const rows = [{ fileId: '1', order: 0 }, { fileId: '2', order: 1 }, { fileId: '3', order: 2 }]
  const cells = {
    '1:a': done('1', 'a', { promptHash: 'old' }), '1:b': done('1', 'b', { promptHash: 'old' }), '1:c': done('1', 'c'),
    '2:a': done('2', 'a'), '2:b': done('2', 'b', { status: 'stale_prompt' }),
    '3:a': { fileId: '3', columnId: 'a', status: 'done', basis: 'not_read', failure: { class: 'corrupt' } },
    '3:b': { fileId: '3', columnId: 'b', status: 'done', basis: 'not_read', failure: { class: 'corrupt' } },
    '3:c': { fileId: '3', columnId: 'c', status: 'done', basis: 'not_read', failure: { class: 'corrupt' } }
  }
  const ctx = ctxOf({ rows, cols, cells, rv: { '1:b': { state: 'edited', value: 'x' } } })
  assert.deepEqual(M.pendingTargets(ctx, t), [['1', 'a'], ['2', 'b'], ['2', 'c']])
  assert.equal(M.fileState(rows[2], ctx).cat, 'bad')
  assert.equal(M.cellInfo(rows[0], cols[0], ctx, t).cat, 'stale')
  assert.equal(M.cellInfo(rows[0], cols[1], ctx, t).cat, 'edited', '锁定格不会变成待重跑')
})

test('格子归类：未约定、需核对（矛盾 / 引文没核验 / 是否没给真值）、大小写不一致、被修订不算需核对', () => {
  const rows = [{ fileId: '1', order: 0 }]
  const yn = cols[1]
  const mk = (extra) => M.cellInfo(rows[0], yn, ctxOf({ rows, cols, cells: { '1:b': done('1', 'b', extra) } }), t)
  assert.equal(mk({ basis: 'silent' }).cat, 'none')
  assert.equal(mk({ value: { type: 'yesno', bool: true } }).cat, 'todo')
  assert.equal(mk({ value: { type: 'yesno' } }).cat, 'check')
  assert.equal(mk({ verified: false, value: { type: 'yesno', bool: true } }).cat, 'check')
  assert.equal(mk({ value: { type: 'yesno', bool: false }, conflict: { kind: 'inconsistent' } }).cat, 'check')
  assert.equal(mk({ value: { type: 'yesno', bool: false }, conflict: { kind: 'amended', quotes: [] } }).cat, 'todo')
  const amt = { id: 'm', title: 'M', prompt: 'pm', type: 'amount' }
  const ci = M.cellInfo(rows[0], amt, ctxOf({ rows, cols: [amt], cells: { '1:m': done('1', 'm', { promptHash: M.promptHash(amt), value: { type: 'amount', text: '大写 USD 55,000,000，小写 USD 60,000,000' }, conflict: { kind: 'words_vs_figures', note: 'n' } }) } }), t)
  assert.equal(ci.cat, 'check')
  assert.equal(ci.d.mismatch, true)
  assert.match(ci.d.why, /大写 USD 55,000,000/)
  const ok = M.cellInfo(rows[0], amt, ctxOf({ rows, cols: [amt], cells: { '1:m': done('1', 'm', { promptHash: M.promptHash(amt), value: { type: 'amount', amount: { value: '25000000', currency: 'USD' } } }) } }), t)
  assert.equal(ok.d.text, 'USD 25,000,000')
})

test('文件状态：运行中排队 / 读取中，部分读取百分比，没读成可重试，文件不在了', () => {
  const rows = [{ fileId: '1', order: 0 }, { fileId: '2', order: 1 }, { fileId: '3', order: 2 }, { fileId: '9', order: 3 }]
  const files = [{ id: '1', path: 'a.docx' }, { id: '2', path: 'b.docx' }, { id: '3', path: 'c.docx' }]
  const cells = {
    '2:a': done('2', 'a', { looked: { windows: '3/3', chars: '62/100' } }),
    '3:a': { fileId: '3', columnId: 'a', status: 'done', basis: 'not_read', failure: { class: 'model_error', retryable: true } }
  }
  const run = { status: 'running' }
  const ctx = ctxOf({ rows, cols: [cols[0]], cells, files, run, runFiles: { 1: { status: 'queued' } } })
  assert.deepEqual(M.fileState(rows[0], ctx), { cat: 'queued', live: 'queued' })
  assert.equal(M.fileState(rows[1], ctx).cat, 'partial')
  assert.equal(M.fileState(rows[1], ctx).pct, 62)
  assert.equal(M.fileState(rows[2], ctx).cat, 'failed')
  assert.equal(M.fileState(rows[3], ctx).cat, 'missing')
})

test('条款位置标签：PDF 用页码，Word 从前文找最近的条款号，找不到就不显示', () => {
  assert.deepEqual(M.clauseLabel({ before: 'x', match: 'y', page: 3 }), { page: 3 })
  assert.deepEqual(M.clauseLabel({ before: '第三条 期限……第二十条 其他 本合同', match: '任何条款' }), { clause: '第二十条' })
  assert.deepEqual(M.clauseLabel({ before: 'See Clause 4.2 and Section 9.1 below', match: 'x' }), { clause: 'Section 9.1' })
  assert.equal(M.clauseLabel({ before: 'nothing', match: 'here' }), '')
})

test('旧版迁移：列类型 number → amount；行按路径对上 fileId；只迁律师确认 / 修改的格子', () => {
  const saved = { version: 1, columns: [{ id: 'amt', title: '金额', prompt: 'p', type: 'number' }, { id: 'yn', title: '是否', prompt: 'p', type: 'yesno' }],
    rows: [{ path: 'a/x.docx' }, { path: 'gone.docx' }],
    cells: { 'a/x.docx': { amt: { status: 'edited', answer: '100 万元' }, yn: { status: 'confirmed', answer: '否，第 3 条排除' } } } }
  const plan = M.migrateLegacy(saved, [{ id: '7', path: 'a/x.docx' }])
  assert.equal(plan.lost, 1)
  assert.equal(plan.set['col:amt'].type, 'amount')
  assert.deepEqual(plan.set['row:7'], { fileId: '7', pathAtAdd: 'a/x.docx', order: 0 })
  assert.equal(plan.set['rv:7:amt'].value, '100 万元')
  assert.equal(plan.set['rv:7:yn'].short, 'no')
  assert.equal(M.migrateLegacy(null, []), null)
  Object.keys(plan.set).forEach((k) => assert.match(k, /^[A-Za-z0-9:._-]{1,160}$/))
})

test('docx：合法 ZIP，正文只有纯文本 run，特殊字符转义，横向页面', () => {
  const bytes = DOCX.buildDocx({ title: 'T & <b>', head: ['文件', '问题'], rows: [[{ main: 'a.docx' }, { main: '是', sub: '理由\n第二行', tag: '需核对' }]], appendixTitle: '出处', appendix: [{ heading: 'h', text: '=CMD()', struck: true }] })
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  const eocd = bytes.length - 22
  assert.equal(view.getUint32(eocd, true), 0x06054b50)
  const count = view.getUint16(eocd + 10, true)
  let p = view.getUint32(eocd + 16, true)
  const out = {}
  for (let i = 0; i < count; i++) {
    const size = view.getUint32(p + 20, true); const nameLen = view.getUint16(p + 28, true); const off = view.getUint32(p + 42, true)
    const name = new TextDecoder().decode(bytes.subarray(p + 46, p + 46 + nameLen))
    const data = bytes.subarray(off + 30 + view.getUint16(off + 26, true), off + 30 + view.getUint16(off + 26, true) + size)
    assert.equal(DOCX.crc32(data), view.getUint32(p + 16, true))
    out[name] = new TextDecoder().decode(data)
    p += 46 + nameLen
  }
  assert.deepEqual(Object.keys(out).sort(), ['[Content_Types].xml', '_rels/.rels', 'word/document.xml'])
  const xml = out['word/document.xml']
  assert.match(xml, /T &amp; &lt;b&gt;/)
  assert.match(xml, /w:orient="landscape"/)
  assert.match(xml, /<w:tblHeader\/>/)
  assert.match(xml, /<w:br\/><w:t xml:space="preserve">第二行/)
  assert.doesNotMatch(xml, /w:fldSimple|w:instrText/)
})

test('review-2407 #3：运行 N 格把调用额度用完时没读成的格子（not_read + model_error）算进去', () => {
  const rows = [{ fileId: '1', order: 0 }]
  const cells = {
    '1:a': done('1', 'a'),
    '1:b': { fileId: '1', columnId: 'b', status: 'done', basis: 'not_read', verified: false, value: { type: 'yesno' }, quotes: [], failure: { class: 'model_error', retryable: true } },
    '1:c': { fileId: '1', columnId: 'c', status: 'done', basis: 'not_read', verified: false, value: { type: 'date' }, quotes: [], failure: { class: 'too_large' } }
  }
  const ctx = ctxOf({ rows, cols, cells })
  assert.deepEqual(M.pendingTargets(ctx, t), [['1', 'b']], '可重试的没读成格进运行；只读了一部分的不算')
})

test('review-2407 #5/#10：旧版是否列认 20 语种的是 / 否，认不出的不锁成“未约定”；没有标题的列名走词条', () => {
  const saved = { version: 1, columns: [{ id: 'yn', title: '', prompt: 'p', type: 'yesno' }],
    rows: [{ path: 'a.docx' }, { path: 'b.docx' }, { path: 'c.docx' }, { path: 'd.docx' }],
    cells: { 'a.docx': { yn: { status: 'confirmed', answer: 'Ja, § 9' } }, 'b.docx': { yn: { status: 'confirmed', answer: 'Non' } },
      'c.docx': { yn: { status: 'confirmed', answer: 'Peut-être' } }, 'd.docx': { yn: { status: 'confirmed', answer: '否，第 3 条排除' } } } }
  const files = ['a', 'b', 'c', 'd'].map((x, i) => ({ id: String(i + 1), path: x + '.docx' }))
  const plan = M.migrateLegacy(saved, files, { yes: ['是', 'Yes', 'Ja', 'Oui'], no: ['否', 'No', 'Nein', 'Non'], colName: (n) => '问题 ' + n })
  assert.equal(plan.set['rv:1:yn'].short, 'yes')
  assert.equal(plan.set['rv:2:yn'].short, 'no')
  assert.equal(plan.set['rv:3:yn'], undefined, '认不出是否的答案不锁定，等重新运行后由律师核对')
  assert.equal(plan.set['rv:4:yn'].short, 'no')
  assert.equal(plan.set['col:yn'].title, '问题 1')
})
