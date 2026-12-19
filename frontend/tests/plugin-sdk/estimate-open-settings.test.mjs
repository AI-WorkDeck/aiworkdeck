// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅录屏第二轮：开跑前的费用预估 extract.estimate（#5）与打开设置里扫描件识别一节的 ui.openSettings（#7）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createPluginDocsBridge, PLUGIN_DOCS_METHODS } from '../../src/utils/pluginDocsBridge.js'

function estimateBridge({ permissions = ['file_read', 'ai'], projectId = 5 } = {}) {
  const calls = []
  const api = { estimateExtractRun: async (...args) => { calls.push(args); return { calls: 12, cents: 1.5, currency: 'USD', approximate: true } } }
  const b = createPluginDocsBridge({
    pluginId: () => 'tabular-review', projectId: () => projectId,
    hasPermission: name => permissions.includes(name), api,
    confirmSpend: async () => true, signIn: async () => true,
  })
  return { b, calls }
}

test('extract.estimate 落到预估 REST，作用域只取宿主值，返回 {calls, cents, currency}', async () => {
  const { b, calls } = estimateBridge()
  assert.ok(PLUGIN_DOCS_METHODS.includes('extract.estimate'))
  const cols = [{ id: 'c1', title: '期限', prompt: '合同期限', type: 'text' }]
  const r = await b.request('extract.estimate', { fileIds: [1, 2], columns: cols, language: 'zh-CN', tableId: 't1', pluginId: 'evil', projectId: 9 })
  assert.equal(r.ok, true)
  assert.deepEqual(r.result, { calls: 12, cents: 1.5, currency: 'USD', approximate: true })
  assert.deepEqual(calls[0], ['tabular-review', 5, { tableId: 't1', fileIds: [1, 2], columns: cols, skip: undefined, language: 'zh-CN' }])
  // tableId 可省（第一次运行前还没有表）
  assert.equal((await b.request('extract.estimate', { fileIds: [1], columns: cols, language: 'zh-CN' })).ok, true)
})

test('extract.estimate 的闸门与 extract.start 相同：file_read + ai、要有项目、参数校验', async () => {
  const cols = [{ id: 'c1', title: 't', prompt: 'p' }]
  assert.equal((await estimateBridge({ permissions: ['ai'] }).b.request('extract.estimate', { fileIds: [1], columns: cols })).error.code, 'permission_denied')
  assert.equal((await estimateBridge({ permissions: ['file_read'] }).b.request('extract.estimate', { fileIds: [1], columns: cols })).error.code, 'permission_denied')
  assert.equal((await estimateBridge({ projectId: null }).b.request('extract.estimate', { fileIds: [1], columns: cols })).error.code, 'no_project')
  const { b, calls } = estimateBridge()
  for (const bad of [{ columns: cols }, { fileIds: [], columns: cols }, { fileIds: [1] }, { fileIds: [1], columns: cols, tableId: 7 }]) {
    assert.equal((await b.request('extract.estimate', bad)).error.code, 'invalid_params')
  }
  assert.equal(calls.length, 0)
})

const source = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')

function pane(permissions) {
  const events = []
  const uni = { $on() {}, $off() {}, $emit: (...args) => events.push(args) }
  const options = new Function('getProjectFiles', 'uni', 'window', 'getAppLanguage', body)(
    async () => [], uni, { addEventListener() {}, removeEventListener() {} }, () => 'zh-CN')
  const vm = { ...options.data(), projectId: 5, pluginId: 'tabular-review', permissions, $refs: {}, $emit() {} }
  for (const [key, fn] of Object.entries(options.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(options.computed)) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  return { vm, events }
}

test('ui.openSettings({section:"ocr"}) 打开设置的 AI 分区并定位到扫描件识别', async () => {
  const h = pane(['ai'])
  const r = await h.vm.handleCall('ui.openSettings', { section: 'ocr' })
  assert.equal(r.ok, true)
  assert.deepEqual(h.events.filter(e => e[0] === 'awd:open-settings').map(e => e[1]), [{ nav: 'ai', service: 'ocr' }])
})

test('ui.openSettings 需 ai 权限，只认白名单分区', async () => {
  const denied = pane(['file_read'])
  assert.equal((await denied.vm.handleCall('ui.openSettings', { section: 'ocr' })).error.code, 'permission_denied')
  const h = pane(['ai'])
  for (const section of ['account', 'team', '', undefined, '__proto__', 'constructor']) {
    assert.equal((await h.vm.handleCall('ui.openSettings', { section })).error.code, 'invalid_params')
  }
  assert.equal(denied.events.length + h.events.filter(e => e[0] === 'awd:open-settings').length, 0)
})
