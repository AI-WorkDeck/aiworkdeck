// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { openPanel, seededHost, runAll, tick } from './lib/panel-env.mjs'

test('工作簿出处显示精确地址与公式，标准文件变化事件刷新旧格子', async (t) => {
  const files = [{ id: '21', path: 'CapTable.xlsx' }, { id: '22', path: 'Standard.docx' }]
  const cols = [{ id: 'amount', title: 'Amount', prompt: 'Amount?', type: 'text', playbookFileId: '22' }]
  const host = await seededHost({ files, cols, answer: () => ({
    basis: 'clause', verified: true, value: { type: 'text', text: '12000' },
    quotes: [{ text: '12000', locator: { type: 'text', quote: '12000', occurrence: 1, cellAddress: 'Sheet1!C14', formula: '=SUM(C2:C13)' } }],
    looked: { playbook: { charsRead: 20000, charsTotal: 40000 } }
  }) })
  await runAll(host, cols, [files[0]])
  await host.call('docs.patch', { id: host.tableId, set: { 'rv:21:amount': { state: 'confirmed' } } })
  const p = await openPanel(host)
  t.after(() => p.close())
  p.cell('21', 'amount').querySelector('button').click()
  await tick(30)
  assert.match(p.q('.src-where').textContent, /Sheet1!C14/)
  assert.match(p.q('.src-where').textContent, /=SUM\(C2:C13\)/)
  assert.match(p.q('.pb-bar').textContent, /50/)
  const cell = [...host.tables.get(host.tableId).cells.values()].find((c) => c.fileId === '21')
  cell.status = 'stale_playbook'
  const before = host.calls('extract.results').length
  host.emit('files.changed', {})
  await tick(50)
  assert.ok(host.calls('extract.results').length > before)
  assert.equal(p.state().cells.get('21:amount').status, 'stale_playbook')
  assert.ok(p.q('.th-stale'), 'A stale playbook must expose rerun even for a previously confirmed cell')
})
