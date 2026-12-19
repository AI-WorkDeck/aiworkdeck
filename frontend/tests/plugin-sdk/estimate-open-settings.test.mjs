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

// 默认：用户刚点进这个插件的 iframe（焦点移进去，宿主窗口 blur）、宿主有用户激活、插件面板看得见
function pane(permissions, { active = true, visible = true, hidden = false, focused = true, clicked = true } = {}) {
  const events = []
  const uni = { $on() {}, $off() {}, $emit: (...args) => events.push(args) }
  const frame = { blurred: 0, blur() { this.blurred++; doc.activeElement = null } }
  const doc = { visibilityState: hidden ? 'hidden' : 'visible', activeElement: focused ? frame : { tagName: 'TEXTAREA' } }
  const options = new Function('getProjectFiles', 'uni', 'window', 'getAppLanguage', 'navigator', 'document', body)(
    async () => [], uni, { addEventListener() {}, removeEventListener() {} }, () => 'zh-CN',
    { userActivation: { isActive: active } }, doc)
  const $el = { getClientRects: () => (visible ? [{ width: 300, height: 400 }] : []) }
  const vm = { ...options.data(), projectId: 5, pluginId: 'tabular-review', permissions, $refs: { pluginFrame: frame }, $el, $emit() {} }
  options.created.call(vm)
  for (const [key, fn] of Object.entries(options.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(options.computed)) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  if (clicked && focused) vm.onHostBlur()
  return { vm, events, frame, doc }
}

const opened = (h) => h.events.filter(e => e[0] === 'awd:open-settings').length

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

test('ui.openSettings 要换当前标签：用户刚在插件里点过、插件面板看得见才开（PR #2416 复核 #5）', async () => {
  for (const opts of [{ active: false }, { visible: false }, { hidden: true }]) {
    const h = pane(['ai'], opts)
    const r = await h.vm.handleCall('ui.openSettings', { section: 'ocr' })
    assert.equal(r.ok, false, JSON.stringify(opts))
    assert.equal(r.error.code, 'permission_denied')
    assert.equal(opened(h), 0)
  }
})

test('ui.openSettings 只认这个插件 iframe 收到的输入：别处打字（焦点不在 iframe）不算（PR #2416 第二轮复核 #5）', async () => {
  const h = pane(['ai'], { focused: false })
  assert.equal((await h.vm.handleCall('ui.openSettings', { section: 'ocr' })).error.code, 'permission_denied')
  assert.equal(opened(h), 0)
})

test('ui.openSettings 一次激活只开一次；点进插件超过约 1 秒不算（PR #2416 第二轮复核 #5）', async () => {
  const h = pane(['ai'])
  assert.equal((await h.vm.handleCall('ui.openSettings', { section: 'ocr' })).ok, true)
  assert.equal((await h.vm.handleCall('ui.openSettings', { section: 'ocr' })).error.code, 'permission_denied', 'repeat call uses the same activation')
  assert.equal(opened(h), 1)
  assert.equal(h.frame.blurred, 1, 'focus leaves the iframe so the next click is seen')
  // 再点进来（焦点重新移进 iframe）是一次新的激活
  h.doc.activeElement = h.frame
  h.vm.onHostBlur()
  assert.equal((await h.vm.handleCall('ui.openSettings', { section: 'ocr' })).ok, true)
  assert.equal(opened(h), 2)

  // 点进插件 1.5 秒后才来的调用（计时器）：不开；焦点还在 iframe 里时让出焦点，用户再点一次就是新的激活
  const late = pane(['ai'])
  late.vm._frameInputAt -= 1500
  assert.equal((await late.vm.handleCall('ui.openSettings', { section: 'ocr' })).error.code, 'permission_denied')
  assert.equal(opened(late), 0)
  assert.equal(late.frame.blurred, 1)
  late.doc.activeElement = late.frame
  late.vm.onHostBlur()
  assert.equal((await late.vm.handleCall('ui.openSettings', { section: 'ocr' })).ok, true)
})

test('宿主窗口 blur 但焦点没进这个插件（切到别的应用）：不算点进插件', async () => {
  const h = pane(['ai'], { clicked: false })
  h.doc.activeElement = { tagName: 'BODY' }
  h.vm.onHostBlur()
  h.doc.activeElement = h.frame
  assert.equal((await h.vm.handleCall('ui.openSettings', { section: 'ocr' })).error.code, 'permission_denied')
})

const overview = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const openTabSrc = (() => {
  const start = overview.indexOf('    openSettingsTab(opts) {')
  const end = overview.indexOf('\n    },\n', start)
  return overview.slice(start + '    '.length, end + '\n    }'.length)
})()

test('设置标签已开在「扫描件识别」时再点一次照样定位（同值先清空、下一拍写回，AdminPane 的 watcher 才会再触发）', () => {
  const ticks = []
  const tab = { id: 'admin-settings', tabType: 'admin-settings', adminNav: 'ai', adminService: 'ocr' }
  const vm = {
    isChatMode: false, splitMode: false, focusedPane: 'left', leftFiles: [tab], rightFiles: [], activeFileIdLeft: 'other',
    triggerWorkbenchResize() {}, $nextTick: (fn) => ticks.push(fn), $t: (k) => k,
  }
  const openSettingsTab = new Function('return {' + openTabSrc + '}')().openSettingsTab.bind(vm)
  const seen = []
  Object.defineProperty(tab, 'adminService', {
    get() { return this._s },
    set(v) { this._s = v; seen.push(v) },
    configurable: true,
  })
  tab._s = 'ocr'
  openSettingsTab({ nav: 'ai', service: 'ocr' })
  for (const fn of ticks.splice(0)) fn()
  assert.deepEqual(seen, ['', 'ocr'])
  assert.equal(vm.activeFileIdLeft, 'admin-settings')
})
