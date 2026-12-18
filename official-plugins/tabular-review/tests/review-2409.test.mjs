// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 宿主 PR #2409 复核（contract-changes 29-30）插件跟上：扫描件识别另行计费时花费旁写一句（只在表里有扫描件时）；
// tableCost.excludedRuns > 0 时不叫全表合计。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

const FILES = [
  { id: '11', path: '05-重大合同/采购合同A.docx' },
  { id: '12', path: '05-重大合同/采购合同B.docx' },
  { id: '14', path: '扫描件/扫描合同.pdf' }
]
const COLS = [{ id: 'coc', title: '控制权变更', prompt: '控制权变更时合同怎么约定？', type: 'text' }]
const NOTE_ZH = '不含扫描件识别（另行计费）'
const NOTE_EN = 'excludes scan recognition (billed separately)'

// ------------------------------------------------------------------ 29
test('#29：表里有扫描件读不了（no_text_layer）时，花费旁写“不含扫描件识别（另行计费）”', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, failures: { 14: 'no_text_layer' } })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const line = p.q('.tr-run').textContent
  assert.match(line, /花费约 \S+ · 不含扫描件识别（另行计费）$/, line)
})

test('#29：英文界面写 excludes scan recognition (billed separately)', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, failures: { 14: 'no_text_layer' } })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host, { language: 'en-US' })
  t.after(() => p.close())
  assert.ok(p.q('.tr-run').textContent.endsWith(' · ' + NOTE_EN), p.q('.tr-run').textContent)
})

test('#29：表里没有扫描件时不写这句；#2409 之前的宿主（cost 不带 ocr）也不写', async (t) => {
  const plain = await seededHost({ files: FILES.slice(0, 2), cols: COLS })
  await runAll(plain, COLS, FILES.slice(0, 2))
  const a = await openPanel(plain)
  t.after(() => a.close())
  assert.match(a.q('.tr-run').textContent, /花费约/)
  assert.doesNotMatch(a.q('.tr-run').textContent, /扫描件识别/)
  const old = await seededHost({ files: FILES, cols: COLS, failures: { 14: 'no_text_layer' }, ocr: false })
  await runAll(old, COLS, FILES)
  const b = await openPanel(old)
  t.after(() => b.close())
  assert.match(b.q('.tr-run').textContent, /花费约/)
  assert.doesNotMatch(b.q('.tr-run').textContent, /扫描件识别/)
})

test('#29：开了 OCR 重读成功后（宿主不标识别过的扫描件），面板开着时仍写这句', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS, failures: { 14: 'no_text_layer' } })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  assert.match(p.q('.tr-run').textContent, new RegExp(NOTE_ZH))
  host.opts.failures = {} // 用户去设置里开了 OCR
  p.q('tr[data-row="14"] td.rowmsg').click(); await tick()
  p.q('.side-foot [data-rowact="retry"]').click()
  await p.until(() => host.calls('extract.start').length === 2 && !M.isActiveRun(p.state().run) && p.state().run.id === 'run2')
  assert.equal(p.q('tr[data-row="14"] td.rowmsg'), null, '这份读出来了')
  assert.match(p.q('.tr-run').textContent, new RegExp('全表合计约 \\S+ · ' + NOTE_ZH), p.q('.tr-run').textContent)
})

// ------------------------------------------------------------------ 30
test('#30：tableCost.excludedRuns > 0（别的币种的运行没加进去）时不叫全表合计，写已记下的 N 次运行合计', async (t) => {
  const host = await seededHost({ files: FILES.slice(0, 2), cols: COLS, excludedRuns: 1 })
  await runAll(host, COLS, FILES.slice(0, 2))
  await runAll(host, COLS, FILES.slice(0, 2))
  const p = await openPanel(host)
  t.after(() => p.close())
  const line = p.q('.tr-run').textContent
  assert.doesNotMatch(line, /全表合计/, line)
  assert.match(line, /本次约 \S+ · 已记下的 2 次运行合计约 \S+$/, line)
  const unit = M.tableCost(new Map(), { id: 'r2', tableCost: { cents: 30, currency: 'USD', runs: 2, settled: true, excludedRuns: 1 } })
  assert.equal(unit.whole, false)
  assert.equal(unit.skipped, 1)
  assert.equal(unit.cents, 30)
  const none = M.tableCost(new Map(), { id: 'r2', tableCost: { cents: 30, currency: 'USD', runs: 2, settled: true, excludedRuns: 0 } })
  assert.equal(none.whole, true, 'excludedRuns 为 0 照旧是全表合计')
})
