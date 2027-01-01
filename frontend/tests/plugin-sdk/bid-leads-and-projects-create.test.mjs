// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Phase 1A host plumbing: global projects.create (project_create permission + userJustActedHere gesture guard +
// clientRequestId idempotency) and global-capable bidLeads (status/search/detail via services.request and bidLeads.*).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createPluginBusinessServices, clonePluginData } from '../../src/utils/pluginBusinessServices.js'

const paneSrc = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
const paneBody = paneSrc.slice(paneSrc.indexOf('<script>') + 8, paneSrc.indexOf('</script>'))
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')

function mountPane({
  permissions = ['project_create', 'network'],
  projectId = null,
  active = true,
  visible = true,
  hidden = false,
  focused = true,
  clicked = true,
  accountScope = '',
  localStorageMap = new Map(),
  throwOnStorageWrite = false,
  projectFiles = [],
  createResp = async (pluginId, payload) => ({ code: 0, data: { projectId: '88', name: payload.name, created: true } }),
  bidLeadsResp = async (pluginId, op, body) => ({ code: 0, data: { op, pluginId, body } }),
  aiResp = async () => ({ code: 0, data: {} }),
} = {}) {
  const events = []
  const calls = { create: [], bidLeads: [] }
  const uni = { $on() {}, $off() {}, $emit: (...args) => events.push(args), showToast() {}, getStorageSync() { return null } }
  const frame = { blurred: 0, blur() { this.blurred++; doc.activeElement = null } }
  const doc = { visibilityState: hidden ? 'hidden' : 'visible', activeElement: focused ? frame : { tagName: 'INPUT' } }
  const storage = {
    getItem: (k) => (localStorageMap.has(k) ? localStorageMap.get(k) : null),
    setItem: (k, v) => { if (throwOnStorageWrite) throw new Error('QuotaExceededError'); localStorageMap.set(k, String(v)) }
  }

  const noop = async () => ({})
  const options = new Function(
    'createPluginProject', 'requestPluginBidLeads', 'createPluginBusinessServices', 'clonePluginData',
    'createPluginVoiceServices', 'createPluginCollectionServices', 'createPluginInsightServices',
    'searchProjectContent', 'getProjectTags', 'getSensitiveOptions', 'previewSensitiveFile', 'desensitizeFile',
    'restoreSensitiveFile', 'getSensitiveRecovery', 'getSensitiveMapping', 'saveSensitiveMapping',
    'getLitigationVisualStatus', 'getLitigationDiagrams', 'getLitigationKickoffPrompt', 'restyleLitigationDiagram',
    'packStatus', 'packInstall', 'getProjectWorklogSummary',
    'getProjectFiles', 'uni', 'window', 'getAppLanguage', 'getResolvedTheme', 'collectThemeTokens', 'panelBrand', 'siteLinks', 'navigator', 'document', 'pluginAiComplete', 'requestPluginIm', 'requestPluginLawFirm', 'invokePluginTool',
    paneBody
  )(
    async (pid, payload) => { calls.create.push([pid, payload]); return createResp(pid, payload) },
    async (pid, op, body) => { calls.bidLeads.push([pid, op, body]); return bidLeadsResp(pid, op, body) },
    createPluginBusinessServices,
    clonePluginData,
    () => ({ request: async () => null, dispose() {} }),
    () => ({ request: async () => null, dispose() {} }),
    () => ({ request: async () => null, dispose() {} }),
    noop, noop, noop, noop, noop,
    noop, noop, noop, noop,
    noop, noop, noop, noop,
    noop, noop, noop,
    async () => projectFiles,
    uni,
    { addEventListener() {}, removeEventListener() {}, localStorage: storage },
    () => 'zh-CN',
    () => 'light',
    () => ({}),
    () => ({ name: 'AI WorkDeck', texts: {} }),
    () => ({ current: 'cn' }),
    { userActivation: { isActive: active } },
    doc,
    aiResp, aiResp, aiResp, aiResp
  )

  const $el = { getClientRects: () => (visible ? [{ width: 400, height: 600 }] : []) }
  const vm = {
    ...options.data(),
    pluginId: 'pitch-materials',
    surface: 'workspace',
    projectId,
    openProjectId: null,
    accountScope,
    permissions,
    businessActions: {},
    $refs: { pluginFrame: frame },
    $el,
    $emit() {},
  }
  options.created.call(vm)
  for (const [k, fn] of Object.entries(options.methods)) vm[k] = fn.bind(vm)
  for (const [k, fn] of Object.entries(options.computed)) Object.defineProperty(vm, k, { get: fn.bind(vm) })
  if (clicked && focused) vm.onHostBlur()
  return { vm, events, calls, frame, doc }
}

test('buildContext advertises projects.create and bidLeads capabilities', () => {
  const h = mountPane()
  const ctx = h.vm.buildContext()
  assert.ok(ctx.capabilities.includes('projects.create'))
  assert.ok(ctx.capabilities.includes('bidLeads'))
})

test('projects.create rejects calls without project_create permission', async () => {
  const h = mountPane({ permissions: ['file_read', 'network'] })
  const res = await h.vm.handleCall('projects.create', { name: '投标-测试项目' })
  assert.equal(res.ok, false)
  assert.equal(res.error.code, 'permission_denied')
  assert.equal(h.calls.create.length, 0)
})

test('projects.create rejects calls without active user gesture in the plugin iframe', async () => {
  for (const opts of [{ active: false }, { visible: false }, { hidden: true }, { focused: false }, { clicked: false }]) {
    const h = mountPane(opts)
    const res = await h.vm.handleCall('projects.create', { name: '投标-无手势' })
    assert.equal(res.ok, false, JSON.stringify(opts))
    assert.equal(res.error.code, 'permission_denied')
    assert.equal(h.calls.create.length, 0)
  }

  // Expired (> 1s) activation is rejected and blurs the iframe so the next click refreshes activation.
  const late = mountPane()
  late.vm._frameInputAt -= 1500
  const expired = await late.vm.handleCall('projects.create', { name: '投标-超时' })
  assert.equal(expired.ok, false)
  assert.equal(expired.error.code, 'permission_denied')
  assert.equal(late.frame.blurred, 1)
  assert.equal(late.calls.create.length, 0)
})

test('projects.create works in global project-less view, forwards clientRequestId, and emits refresh only when created', async () => {
  const h = mountPane({ projectId: null })
  const first = await h.vm.handleCall('projects.create', {
    name: '  投标-某国企-常年法律顾问  ',
    clientRequestId: 'lead-123',
  })
  assert.equal(first.ok, true)
  assert.deepEqual(first.result, { projectId: '88', name: '投标-某国企-常年法律顾问', created: true })
  assert.deepEqual(h.calls.create[0], ['pitch-materials', {
    name: '投标-某国企-常年法律顾问',
    projectType: 'BLANK',
    clientRequestId: 'lead-123',
  }])
  assert.equal(h.events.filter(e => e[0] === 'awd:projects-changed').length, 1)

  // Same activation cannot be reused without a new click.
  const secondWithoutClick = await h.vm.handleCall('projects.create', { name: '重复', clientRequestId: 'lead-123' })
  assert.equal(secondWithoutClick.ok, false)
  assert.equal(secondWithoutClick.error.code, 'permission_denied')

  // Replay returning created: false does not emit awd:projects-changed again.
  const replay = mountPane({
    projectId: null,
    createResp: async () => ({ code: 0, data: { projectId: '88', name: '投标-某国企-常年法律顾问', created: false } }),
  })
  const replayRes = await replay.vm.handleCall('projects.create', { name: '投标-某国企-常年法律顾问', clientRequestId: 'lead-123' })
  assert.equal(replayRes.ok, true)
  assert.deepEqual(replayRes.result, { projectId: '88', name: '投标-某国企-常年法律顾问', created: false })
  assert.equal(replay.events.filter(e => e[0] === 'awd:projects-changed').length, 0)
})

test('projects.create validates name and clientRequestId length', async () => {
  const bad1 = mountPane()
  assert.equal((await bad1.vm.handleCall('projects.create', { name: '   ' })).error.code, 'invalid_params')
  const bad2 = mountPane()
  assert.equal((await bad2.vm.handleCall('projects.create', { name: 'a'.repeat(121) })).error.code, 'invalid_params')
  const bad3 = mountPane()
  assert.equal((await bad3.vm.handleCall('projects.create', { name: 'ok', clientRequestId: 'x'.repeat(129) })).error.code, 'invalid_params')
})

test('bidLeads works in global project-less view via services.request and direct bidLeads.* methods', async () => {
  const h = mountPane({ projectId: null, permissions: ['network'] })
  const status = await h.vm.handleCall('services.request', { service: 'bidLeads', operation: 'status', params: {} })
  assert.equal(status.ok, true)
  assert.deepEqual(h.calls.bidLeads[0], ['pitch-materials', 'status', {}])

  const search = await h.vm.handleCall('bidLeads.search', { keywords: ['法律顾问'], regions: ['广东省'], requestId: 'req-1' })
  assert.equal(search.ok, true)
  assert.deepEqual(h.calls.bidLeads[1], ['pitch-materials', 'search', { keywords: ['法律顾问'], regions: ['广东省'] }])

  const detail = await h.vm.handleCall('bidLeads.detail', { leadId: '5e7ee' })
  assert.equal(detail.ok, true)
  assert.deepEqual(h.calls.bidLeads[2], ['pitch-materials', 'detail', { leadId: '5e7ee' }])
})

test('bidLeads rejects calls without network permission or with unknown operations', async () => {
  const noNet = mountPane({ projectId: null, permissions: ['file_read'] })
  assert.equal((await noNet.vm.handleCall('bidLeads.status', {})).error.code, 'permission_denied')
  assert.equal((await noNet.vm.handleCall('services.request', { service: 'bidLeads', operation: 'search', params: {} })).error.code, 'permission_denied')
  assert.equal(noNet.calls.bidLeads.length, 0)

  const badOp = mountPane({ projectId: null, permissions: ['network'] })
  assert.equal((await badOp.vm.handleCall('services.request', { service: 'bidLeads', operation: 'dropTable', params: {} })).error.code, 'unknown_operation')
  assert.equal(badOp.calls.bidLeads.length, 0)
})

test('plugin storage is partitioned by account scope without leaking account identifiers via postMessage and propagates write failures', async () => {
  const sharedLocalStorage = new Map()
  const userA = mountPane({ accountScope: 'u101', localStorageMap: sharedLocalStorage })
  const userB = mountPane({ accountScope: 'u202', localStorageMap: sharedLocalStorage })

  assert.equal(userA.vm.buildContext().accountKey, undefined, 'host must not send account identifiers over postMessage')
  assert.equal(userB.vm.buildContext().accountKey, undefined, 'host must not send account identifiers over postMessage')
  assert.equal((await userA.vm.handleCall('storage.set', { key: 'pendingAutoBid', value: { leadId: 'L1' } })).ok, true)
  assert.deepEqual((await userA.vm.handleCall('storage.get', { key: 'pendingAutoBid' })).result.value, { leadId: 'L1' })
  assert.equal((await userB.vm.handleCall('storage.get', { key: 'pendingAutoBid' })).result.value, null)

  const failing = mountPane({ accountScope: 'u101', throwOnStorageWrite: true })
  const failed = await failing.vm.handleCall('storage.set', { key: 'pendingAutoBid', value: { leadId: 'L2' } })
  assert.equal(failed.ok, false)
  assert.equal(failed.error.code, 'quota_exceeded')
})

test('ui.openSettings rejects removed mcp section, accepts ocr, and files.list preserves updatedAt', async () => {
  const h = mountPane({
    permissions: ['ai', 'file_read'],
    projectId: 7,
    projectFiles: [{ id: 12, name: 'draft.docx', parentId: null, isFolder: false, fileSize: 2048, updatedAt: '2026-12-27T19:00:00' }]
  })
  const rejected = await h.vm.handleCall('ui.openSettings', { section: 'mcp' })
  assert.equal(rejected.ok, false)
  assert.equal(rejected.error.code, 'invalid_params')

  const openedOcr = await h.vm.handleCall('ui.openSettings', { section: 'ocr' })
  assert.equal(openedOcr.ok, true)
  assert.deepEqual(h.events.filter(e => e[0] === 'awd:open-settings').map(e => e[1]), [{ nav: 'ai', service: 'ocr' }])

  const list = await h.vm.handleCall('files.list', {})
  assert.equal(list.ok, true)
  assert.deepEqual(list.result.files, [{ id: '12', path: 'draft.docx', name: 'draft.docx', size: 2048, updatedAt: '2026-12-27T19:00:00' }])
})

test('bidLeads propagates structured Gateway errorCode from HTTP non-200 rejection', async () => {
  const h = mountPane({
    projectId: null,
    permissions: ['network'],
    bidLeadsResp: async () => {
      const err = new Error('账户余额不足，请先前往官网充值后重试')
      err.status = 409
      err.data = { code: 1, errorCode: 'NO_CREDITS', message: '账户余额不足，请先前往官网充值后重试' }
      throw err
    }
  })
  const res = await h.vm.handleCall('services.request', { service: 'bidLeads', operation: 'search', params: { keywords: ['法律顾问'] } })
  assert.equal(res.ok, false)
  assert.equal(res.error.code, 'NO_CREDITS')
  assert.match(res.error.message, /余额不足/)
})

// 面板里已经点过东西（比如「搜一次」）之后，第一次点「准备投标」不能被拒（dev-board#2934）。
test('projects.create accepts the first click made while the plugin already holds the focus', async () => {
  const h = mountPane()
  h.vm._frameInputAt -= 10000
  h.vm._frameFocusedAt -= 10000
  const res = await h.vm.handleCall('projects.create', { name: '投标-焦点一直在面板里' })
  assert.equal(res.ok, true)

  // 同一次点击只能用一次
  const again = await h.vm.handleCall('projects.create', { name: '重复' })
  assert.equal(again.error.code, 'permission_denied')
  assert.equal(h.calls.create.length, 1)
})

test('projects.create does not take a recent host click for a plugin click', async () => {
  const h = mountPane()
  h.vm._frameInputAt -= 10000
  h.vm._frameFocusedAt -= 10000
  h.vm.onHostInput()
  const res = await h.vm.handleCall('projects.create', { name: '宿主点击' })
  assert.equal(res.error.code, 'permission_denied')
  assert.equal(h.calls.create.length, 0)
})

test('the plugin gives the focus back after a paid search so the next click counts at once', async () => {
  const h = mountPane({ permissions: ['project_create', 'network'] })
  h.vm._frameInputAt -= 3000
  h.vm._frameFocusedAt -= 3000
  await h.vm.handleCall('services.request', { service: 'bidLeads', operation: 'status', params: {} })
  assert.equal(h.frame.blurred, 0)
  await h.vm.handleCall('services.request', { service: 'bidLeads', operation: 'search', params: { keywords: ['法律'] } })
  assert.equal(h.frame.blurred, 1)

  h.doc.activeElement = h.frame
  h.vm.onHostBlur()
  assert.equal((await h.vm.handleCall('projects.create', { name: '投标-搜完就点' })).ok, true)
})

// A panel may send a failed call again by itself, so these two must not look like an ordinary failure (dev-board#3198).
for (const [code, mark] of [['maybe_processed', { status: 502, maybeProcessed: true }], ['maintenance', { status: 503, maintenance: true }]]) {
  test(`a call stopped by ${code} tells the panel so`, async () => {
    const fail = async () => { throw Object.assign(new Error('x'), mark) }
    const h = mountPane({ permissions: ['project_create', 'network', 'ai', 'im', 'lawfirm'], projectId: 7, createResp: fail, bidLeadsResp: fail, aiResp: fail })
    const codes = {}
    for (const [method, params] of [['projects.create', { name: 'A' }], ['bidLeads.search', { keywords: ['a'] }],
      ['services.request', { service: 'bidLeads', operation: 'search', params: { keywords: ['a'] } }], ['ai.request', { prompt: 'a' }],
      ['im.request', { action: 'agentReply' }], ['lawfirm.request', { action: 'save' }], ['tools.invoke', { name: 'a' }]]) {
      codes[method] = (await h.vm.handleCall(method, params)).error.code
    }
    assert.deepEqual([...new Set(Object.values(codes))], [code], JSON.stringify(codes))
  })
}
