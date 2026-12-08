// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2024（巡检 20261204-1720）：Excel「工作表与视图 › 删除当前表」一点就删掉整张表和其上数据，
// 没有任何确认。现在先弹确认（写明表名），确认才删，取消不动。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/EditorToolbar.vue', import.meta.url), 'utf8')
const start = source.indexOf('    deleteCalcSheet(sheet) {')
const end = source.indexOf('    toggleCalcProtect() {', start)
const deleteCalcSheet = Function('return ({' + source.slice(start, end) + '})')().deleteCalcSheet

function ctx(confirm) {
  const ops = [], modals = []
  globalThis.uni = { showModal: (o) => { modals.push(o); o.success({ confirm, cancel: !confirm }) } }
  return {
    ops, modals,
    calcState: { sheet: '应收账款' },
    $t: (k, p) => k + (p ? JSON.stringify(p) : ''),
    runCalcOp: async (action, params, refresh) => { ops.push([action, params, refresh]); return { success: true } },
  }
}

test('删除当前表先确认，确认框写明表名；确认后才删', async () => {
  const c = ctx(true)
  const r = await deleteCalcSheet.call(c)
  assert.equal(c.modals.length, 1)
  assert.match(c.modals[0].content, /calcSheetDeleteConfirm.*应收账款/)
  assert.equal(c.modals[0].confirmText, 'editor.toolbar.calcSheetDelete')
  assert.deepEqual(c.ops, [['sheet_manage_sheets', { action: 'delete', name: '应收账款' }, true]])
  assert.deepEqual(r, { success: true })
})

test('取消：表不动', async () => {
  const c = ctx(false)
  assert.equal(await deleteCalcSheet.call(c), null)
  assert.deepEqual(c.ops, [])
})

test('工作表标签右键删除（巡检 20261203-0330）：删的是右键的那张表，同样先确认', async () => {
  const c = ctx(true)
  await deleteCalcSheet.call(c, '费用明细')
  assert.match(c.modals[0].content, /费用明细/)
  assert.deepEqual(c.ops, [['sheet_manage_sheets', { action: 'delete', name: '费用明细' }, true]])
})
