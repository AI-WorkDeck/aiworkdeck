// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 300 份 × 20 列：挂上的格子不超过 1,500 个；滚动换行；单格更新原地替换不重建整表。
import test from 'node:test'
import assert from 'node:assert/strict'
import { M, openPanel, seededHost, runAll, tick, wait } from './lib/panel-env.mjs'

const FILES = Array.from({ length: 300 }, (_, i) => ({ id: String(1000 + i), path: '05-重大合同/批次' + (i % 7) + '/合同' + String(i).padStart(3, '0') + '.docx' }))
const COLS = Array.from({ length: 20 }, (_, i) => ({ id: 'c' + i, title: '问题 ' + (i + 1), prompt: '第 ' + (i + 1) + ' 个问题？', type: i % 4 === 0 ? 'yesno' : i % 4 === 1 ? 'date' : 'text' }))

test('300 × 20：挂上的格子 ≤ 1,500，滚动到第 200 行换行，计数仍是全表', async (t) => {
  const host = await seededHost({ files: FILES, cols: COLS })
  await runAll(host, COLS, FILES)
  const p = await openPanel(host)
  t.after(() => p.close())
  const cells = () => p.qa('td[data-cell]').length
  const rowIds = () => p.qa('tbody tr.r').map((tr) => tr.dataset.row)
  assert.ok(cells() > 0)
  assert.ok(cells() <= 1500, 'cells mounted: ' + cells())
  assert.ok(rowIds().includes('1000'))
  assert.ok(!rowIds().includes('1200'))
  // 占位行撑出总高度：上 0 + 下 (300 - 挂上的行) × 72
  const spacers = p.qa('tbody tr.spacer td').map((td) => parseInt(td.style.height, 10))
  assert.equal(spacers[0] + spacers[1] + rowIds().length * 72, 300 * 72)
  assert.match(p.q('.tr-count').textContent, /300 份/)
  assert.match(p.q('.tr-count').textContent, /6000 格/)

  const wrap = p.q('.grid-wrap')
  wrap.scrollTop = 200 * 72
  wrap.dispatchEvent(new p.w.Event('scroll'))
  await wait(40); await tick()
  assert.ok(rowIds().includes('1200'), 'row 200 mounted after scroll')
  assert.ok(!rowIds().includes('1000'), 'row 0 unmounted after scroll')
  assert.ok(cells() <= 1500)

  // 键盘移动到可视区外的行会自动滚动
  p.cell('1200', 'c0').querySelector('button').click(); await tick()
  for (let i = 0; i < 40; i++) p.key('ArrowDown')
  await wait(40); await tick()
  assert.equal(p.state().sel.row, '1240')
  assert.ok(rowIds().includes('1240'))

  // 单格更新：只换掉那一行
  p.cell('1241', 'c2').querySelector('button').click(); await tick(20)
  p.q('[data-act="confirm"]').click(); await tick(20)
  assert.ok(M.isLocked(p.state().T.rv.get('1241:c2')))
  p.cell('1241', 'c2').querySelector('button').click(); await tick(20)
  const before = p.q('tr[data-row="1241"]')
  const other = p.q('tr[data-row="1238"]')
  p.q('[data-act="unconfirm"]').click(); await tick(20)
  assert.ok(!p.state().T.rv.get('1241:c2'))
  assert.notEqual(p.q('tr[data-row="1241"]'), before, '被改的行换了新节点')
  assert.equal(p.q('tr[data-row="1238"]'), other, '别的行不重建')
})
