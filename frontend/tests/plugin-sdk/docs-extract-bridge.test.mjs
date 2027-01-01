// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2506 PR-B：docs.* / extract.* / ai.status / ai.signIn 宿主桥（utils/pluginDocsBridge.js）。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createPluginDocsBridge, PLUGIN_DOCS_METHODS } from '../../src/utils/pluginDocsBridge.js'

function fakeApi(overrides = {}) {
  const calls = []
  const rec = (name, result) => async (...args) => { calls.push([name, ...args]); return typeof result === 'function' ? result(...args) : result }
  const api = {
    listPluginDocs: rec('listPluginDocs', { docs: [] }),
    createPluginDoc: rec('createPluginDoc', { doc: { id: 'd1' } }),
    getPluginDoc: rec('getPluginDoc', { doc: { id: 'd1' }, entries: [] }),
    patchPluginDoc: rec('patchPluginDoc', { version: 2, entries: [] }),
    renamePluginDoc: rec('renamePluginDoc', {}),
    deletePluginDoc: rec('deletePluginDoc', {}),
    startExtractRun: rec('startExtractRun', { runId: 'r1' }),
    getExtractRun: rec('getExtractRun', { run: { id: 'r1', status: 'awaiting_confirmation' }, files: [] }),
    getActiveExtractRun: rec('getActiveExtractRun', { run: null, files: [] }),
    getExtractCells: rec('getExtractCells', { cells: [], maxSeq: 0 }),
    confirmExtractRun: rec('confirmExtractRun', {}),
    cancelExtractRun: rec('cancelExtractRun', {}),
    resumeExtractRun: rec('resumeExtractRun', {}),
    getExtractPassage: rec('getExtractPassage', { before: 'a', match: 'b', after: 'c' }),
    parseExtractDrl: rec('parseExtractDrl', { columns: [{ title: 'C1', prompt: 'Q1', type: 'text' }], sourceName: 'drl.docx', truncated: false }),
    suggestExtractColumns: rec('suggestExtractColumns', { columns: [{ id: 'coc', title: 'COC', prompt: 'Check COC', type: 'yesno' }], tableInstructions: 'Buyer posture' }),
    improveExtractPrompt: rec('improveExtractPrompt', { prompt: 'Refined legal prompt', guidance: 'Check definitions' }),
    getPluginAiStatus: rec('getPluginAiStatus', { ready: true, channel: 'platform' }),
    askTabularTable: rec('askTabularTable', { answer: 'ok', citations: [] }),
    previewTabularBatch: rec('previewTabularBatch', { previewId: 'pv_1', affectedCells: 1 }),
    applyTabularBatch: rec('applyTabularBatch', { batchId: 'b_1', appliedCells: 1 }),
    undoTabularBatch: rec('undoTabularBatch', { batchId: 'b_1', restoredEntries: 1 }),
    generateTabularDdReport: rec('generateTabularDdReport', { fileId: '777', filePath: '尽调报告/report.docx' }),
    listTabularNotifications: rec('listTabularNotifications', { notifications: [], unread: 0 }),
    readTabularNotification: rec('readTabularNotification', {}),
    listTabularMembers: rec('listTabularMembers', { currentUserId: 1, canWrite: true, canShare: true, members: [] }),
    listTabularAssignments: rec('listTabularAssignments', { assignments: {} }),
    assignTabularRows: rec('assignTabularRows', { assignments: {} }),
    getTabularCommentCounts: rec('getTabularCommentCounts', { counts: {} }),
    listTabularComments: rec('listTabularComments', { comments: [] }),
    addTabularComment: rec('addTabularComment', { comment: { id: 'cm1' } }),
    resolveTabularComment: rec('resolveTabularComment', { comment: { id: 'cm1', resolved: true } }),
    listTabularAudit: rec('listTabularAudit', { events: [] }),
    recordTabularAudit: rec('recordTabularAudit', { event: { id: 'ev1' } }),
    listTabularShares: rec('listTabularShares', { shares: [] }),
    createTabularShare: rec('createTabularShare', { share: { id: 'sh1' }, token: 'tok', sharePath: '/share/tabular/tok' }),
    revokeTabularShare: rec('revokeTabularShare', { share: { id: 'sh1', status: 'REVOKED' } }),
    listTabularTemplates: rec('listTabularTemplates', { templates: [], currentUserId: 1 }),
    saveTabularTemplate: rec('saveTabularTemplate', { template: { id: 'tpl1', name: 'M&A' } }),
    deleteTabularTemplate: rec('deleteTabularTemplate', { deleted: true, id: 'tpl1' }),
  }
  for (const [k, v] of Object.entries(overrides)) api[k] = rec(k, v)
  return { api, calls }
}

function bridge({ permissions = ['file_read', 'ai'], projectId = 5, api, confirm = true, signIn = true } = {}) {
  const dialogs = []
  const b = createPluginDocsBridge({
    pluginId: () => 'tabular-review', projectId: () => projectId,
    hasPermission: name => permissions.includes(name), api,
    confirmSpend: async run => { dialogs.push(run); return confirm },
    signIn: async () => signIn,
  })
  return { b, dialogs }
}

test('非本桥方法返回 null，交回 PluginPane 原 switch', async () => {
  const { api } = fakeApi()
  const { b } = bridge({ api })
  for (const m of ['ai.request', 'files.list', 'docs.unknown', 'extract']) assert.equal(await b.request(m, {}), null)
  assert.ok(PLUGIN_DOCS_METHODS.includes('extract.passage') && PLUGIN_DOCS_METHODS.includes('ai.signIn'))
})

test('每个方法落到对应 REST，pluginId/projectId 只取宿主值', async () => {
  const { api, calls } = fakeApi()
  const { b } = bridge({ api })
  const spoof = { pluginId: 'evil', projectId: 999 }
  const cases = [
    ['docs.list', { kind: 'tabular-review.table', ...spoof }, ['listPluginDocs', 'tabular-review', 5, 'tabular-review.table']],
    ['docs.create', { name: '表', kind: 'k', ...spoof }, ['createPluginDoc', 'tabular-review', 5, { name: '表', kind: 'k' }]],
    ['docs.get', { id: 'd1', prefix: 'rv:', limit: 100, ...spoof }, ['getPluginDoc', 'tabular-review', 5, 'd1', { prefix: 'rv:', keys: undefined, after: undefined, limit: 100 }]],
    ['docs.patch', { id: 'd1', set: { a: { v: [1, null] } }, remove: ['b'], ...spoof }, ['patchPluginDoc', 'tabular-review', 5, 'd1', { set: { a: { v: [1, null] } }, remove: ['b'], ifVersions: undefined }]],
    ['docs.rename', { id: 'd1', name: 'n', ...spoof }, ['renamePluginDoc', 'tabular-review', 5, 'd1', { name: 'n' }]],
    ['docs.delete', { id: 'd1', ...spoof }, ['deletePluginDoc', 'tabular-review', 5, 'd1']],
    ['extract.start', { tableId: 't1', files: ['42'], columns: [{ id: 'c1' }], language: 'zh-CN', ...spoof }, ['startExtractRun', 'tabular-review', 5, { tableId: 't1', files: ['42'], columns: [{ id: 'c1' }], language: 'zh-CN' }]],
    ['extract.status', { runId: 'r1', ...spoof }, ['getExtractRun', 'tabular-review', 5, 'r1']],
    ['extract.status', { tableId: 't1' }, ['getActiveExtractRun', 'tabular-review', 5, 't1']],
    ['extract.results', { tableId: 't1', sinceSeq: 3, limit: 500, ...spoof }, ['getExtractCells', 'tabular-review', 5, 't1', { sinceSeq: 3, limit: 500 }]],
    ['extract.cancel', { runId: 'r1' }, ['cancelExtractRun', 'tabular-review', 5, 'r1']],
    ['extract.resume', { runId: 'r1' }, ['resumeExtractRun', 'tabular-review', 5, 'r1']],
    ['extract.passage', { tableId: 't1', fileId: '42', quote: 'q', occurrence: 2, ...spoof }, ['getExtractPassage', 'tabular-review', 5, { tableId: 't1', fileId: '42', quote: 'q', occurrence: 2 }]],
    ['ai.status', { ...spoof }, ['getPluginAiStatus', 'tabular-review']],
    ['tabular.members', { ...spoof }, ['listTabularMembers', 'tabular-review', 5]],
    ['tabular.notifications.list', { page: 2, ...spoof }, ['listTabularNotifications', 'tabular-review', 5, 2]],
    ['tabular.notifications.read', { id: '00000000-0000-0000-0000-000000000001', ...spoof }, ['readTabularNotification', 'tabular-review', 5, '00000000-0000-0000-0000-000000000001']],
    ['tabular.assignments.list', { tableId: 't1', ...spoof }, ['listTabularAssignments', 'tabular-review', 5, 't1']],
    ['tabular.assignments.set', { tableId: 't1', fileIds: ['42'], assigneeUserId: 2, ...spoof }, ['assignTabularRows', 'tabular-review', 5, 't1', { fileIds: ['42'], assigneeUserId: 2 }]],
    ['tabular.comments.counts', { tableId: 't1', ...spoof }, ['getTabularCommentCounts', 'tabular-review', 5, 't1']],
    ['tabular.comments.list', { tableId: 't1', fileId: '42', columnId: 'coc', ...spoof }, ['listTabularComments', 'tabular-review', 5, 't1', { fileId: '42', columnId: 'coc' }]],
    ['tabular.comments.add', { tableId: 't1', fileId: '42', columnId: 'coc', body: 'Check', ...spoof }, ['addTabularComment', 'tabular-review', 5, 't1', { fileId: '42', columnId: 'coc', parentId: undefined, body: 'Check' }]],
    ['tabular.comments.resolve', { tableId: 't1', commentId: 'cm1', resolved: true, ...spoof }, ['resolveTabularComment', 'tabular-review', 5, 't1', 'cm1', { resolved: true }]],
    ['tabular.audit.list', { tableId: 't1', fileId: '42', columnId: 'coc', limit: 50, ...spoof }, ['listTabularAudit', 'tabular-review', 5, 't1', { fileId: '42', columnId: 'coc', limit: 50, after: undefined }]],
    ['tabular.audit.record', { tableId: 't1', fileId: '42', columnId: 'coc', eventType: 'CELL_LOCKED', oldValue: 'unlocked', newValue: 'locked', ...spoof }, ['recordTabularAudit', 'tabular-review', 5, 't1', { fileId: '42', columnId: 'coc', eventType: 'CELL_LOCKED', oldValue: 'unlocked', newValue: 'locked', detail: undefined }]],
    ['tabular.shares.list', { tableId: 't1', ...spoof }, ['listTabularShares', 'tabular-review', 5, 't1']],
    ['tabular.shares.create', { tableId: 't1', selectedColumns: ['coc'], title: 'External', ...spoof }, ['createTabularShare', 'tabular-review', 5, 't1', { tableId: 't1', selectedColumns: ['coc'], title: 'External' }]],
    ['tabular.shares.revoke', { tableId: 't1', shareId: 'sh1', ...spoof }, ['revokeTabularShare', 'tabular-review', 5, 't1', 'sh1']],
    ['extract.suggestColumns', { goal: 'M&A buyer DD', sampleFileIds: ['42'], ...spoof }, ['suggestExtractColumns', 'tabular-review', 5, { goal: 'M&A buyer DD', sampleFileIds: ['42'] }]],
    ['extract.improvePrompt', { title: 'COC', prompt: 'Change of control', type: 'choice', ...spoof }, ['improveExtractPrompt', 'tabular-review', 5, { title: 'COC', prompt: 'Change of control', type: 'choice' }]],
    ['tabular.templates.list', { ...spoof }, ['listTabularTemplates', 'tabular-review', 5]],
    ['tabular.templates.save', { name: 'Buyer DD', columns: [{ id: 'c1', title: 'COC', prompt: 'Check COC', type: 'yesno' }], ...spoof }, ['saveTabularTemplate', 'tabular-review', 5, { name: 'Buyer DD', columns: [{ id: 'c1', title: 'COC', prompt: 'Check COC', type: 'yesno' }] }]],
    ['tabular.templates.delete', { templateId: 'tpl1', ...spoof }, ['deleteTabularTemplate', 'tabular-review', 5, 'tpl1']],
  ]
  for (const [method, params, expected] of cases) {
    calls.length = 0
    const out = await b.request(method, params)
    assert.equal(out.ok, true, method)
    assert.deepEqual(calls, [expected], method)
  }
  assert.deepEqual((await b.request('docs.list', {})).result, { docs: [] })
  assert.deepEqual((await b.request('extract.cancel', { runId: 'r1' })).result, {})
})

test('权限：extract.* 需 file_read+ai，ai.* 需 ai，docs.* 不需要', async () => {
  const { api, calls } = fakeApi()
  const code = async (permissions, method, params) => (await bridge({ permissions, api }).b.request(method, params)).error?.code
  assert.equal(await code(['ai'], 'extract.start', { tableId: 't', files: [], columns: [] }), 'permission_denied')
  assert.equal(await code(['file_read'], 'extract.status', { runId: 'r' }), 'permission_denied')
  assert.equal(await code(['file_read'], 'ai.status', {}), 'permission_denied')
  assert.equal(await code(['file_read'], 'ai.signIn', {}), 'permission_denied')
  assert.equal(calls.length, 0)
  assert.equal((await bridge({ permissions: [], api }).b.request('docs.list', {})).ok, true)
  assert.equal((await bridge({ permissions: ['ai'], api }).b.request('ai.status', {})).ok, true)
})

test('没有项目时 docs/extract 回 no_project；ai.status 不依赖项目', async () => {
  const { api, calls } = fakeApi()
  const { b } = bridge({ api, projectId: '' })
  assert.equal((await b.request('docs.list', {})).error.code, 'no_project')
  assert.equal((await b.request('extract.status', { runId: 'r' })).error.code, 'no_project')
  assert.equal(calls.length, 0)
  assert.equal((await b.request('ai.status', {})).ok, true)
})

test('错误映射：reason 原样作错误码，run_in_progress 带 runId，其余 invoke_failed', async () => {
  const reject = err => () => { throw err }
  let { api } = fakeApi({ patchPluginDoc: reject(Object.assign(new Error('too big'), { reason: 'quota_exceeded' })) })
  let out = await bridge({ api }).b.request('docs.patch', { id: 'd1', set: {} })
  assert.deepEqual(out, { ok: false, error: { code: 'quota_exceeded', message: 'too big' } })

  ;({ api } = fakeApi({ listPluginDocs: reject(new Error('Network down')) }))
  out = await bridge({ api }).b.request('docs.list', {})
  assert.deepEqual(out, { ok: false, error: { code: 'invoke_failed', message: 'Network down' } })

  ;({ api } = fakeApi({ startExtractRun: { runId: 'r9', inProgress: true } }))
  out = await bridge({ api }).b.request('extract.start', { tableId: 't1', files: ['1'], columns: [] })
  assert.equal(out.ok, false)
  assert.equal(out.error.code, 'run_in_progress')
  assert.equal(out.error.runId, 'r9')
  assert.equal(typeof out.error.message, 'string')

  const { b } = bridge({ api })
  assert.equal((await b.request('docs.patch', { id: 'd1', set: [] })).error.code, 'invalid_params')
  assert.equal((await b.request('docs.get', { id: '' })).error.code, 'invalid_params')
  assert.equal((await b.request('extract.status', {})).error.code, 'invalid_params')
})

test('extract.confirm 先弹宿主费用框；拒绝或状态不对都不调 confirm', async () => {
  let { api, calls } = fakeApi()
  let { b, dialogs } = bridge({ api, confirm: false })
  let out = await b.request('extract.confirm', { runId: 'r1' })
  assert.equal(out.error.code, 'declined')
  assert.equal(dialogs.length, 1)
  assert.ok(!calls.some(c => c[0] === 'confirmExtractRun'))

  ;({ api, calls } = fakeApi({ getExtractRun: { run: { id: 'r1', status: 'running' }, files: [] } }))
  ;({ b, dialogs } = bridge({ api, confirm: true }))
  out = await b.request('extract.confirm', { runId: 'r1' })
  assert.equal(out.error.code, 'invalid_state')
  assert.equal(dialogs.length, 0)
  assert.ok(!calls.some(c => c[0] === 'confirmExtractRun'))

  ;({ api, calls } = fakeApi())
  ;({ b, dialogs } = bridge({ api, confirm: true }))
  out = await b.request('extract.confirm', { runId: 'r1', pluginId: 'evil' })
  assert.deepEqual(out, { ok: true, result: {} })
  assert.equal(dialogs[0].id, 'r1')
  assert.deepEqual(calls.map(c => c[0]), ['getExtractRun', 'confirmExtractRun'])
  assert.deepEqual(calls[1], ['confirmExtractRun', 'tabular-review', 5, 'r1'])
})

test('ai.signIn 就地登录并回 {connected}', async () => {
  const { api } = fakeApi()
  assert.deepEqual(await bridge({ api, signIn: true }).b.request('ai.signIn', {}), { ok: true, result: { connected: true } })
  assert.deepEqual(await bridge({ api, signIn: false }).b.request('ai.signIn', {}), { ok: true, result: { connected: false } })
})

test('extract.parseDrl 与 fileGroups/dependencyValues 参数校验及转发', async () => {
  const { api, calls } = fakeApi()
  const { b } = bridge({ api })
  assert.equal((await b.request('extract.parseDrl', {})).error.code, 'invalid_params')
  const okDrl = await b.request('extract.parseDrl', { fileId: '7', language: 'zh-CN', maxColumns: 20, pluginId: 'evil', projectId: 999 })
  assert.equal(okDrl.ok, true)
  assert.deepEqual(calls[0], ['parseExtractDrl', 'tabular-review', 5, { fileId: '7', language: 'zh-CN', maxColumns: 20 }])

  calls.length = 0
  assert.equal((await b.request('extract.start', { tableId: 't1', files: ['1'], columns: [{ id: 'c1' }], fileGroups: [] })).error.code, 'invalid_params')
  const okStart = await b.request('extract.start', { tableId: 't1', files: ['1'], columns: [{ id: 'c1' }], language: 'zh-CN', fileGroups: { '1': ['1', '2'] }, dependencyValues: { '1': { c0: { basis: 'clause', text: 'PRC' } } } })
  assert.equal(okStart.ok, true)
  assert.deepEqual(calls[0][3].fileGroups, { '1': ['1', '2'] })
})

test('tabular.* 路由、参数消毒与权限门禁（dev-board#2557）', async () => {
  const { api, calls } = fakeApi()
  const { b } = bridge({ permissions: ['file_read', 'file_write', 'ai'], api })
  const spoof = { pluginId: 'evil', projectId: 999 }
  const cases = [
    ['tabular.ask', { tableId: 't1', question: '汇总红旗', fileIds: ['1'], language: 'zh-CN', ...spoof }, ['askTabularTable', 'tabular-review', 5, 't1', { question: '汇总红旗', fileIds: ['1'], language: 'zh-CN' }]],
    ['tabular.batchPreview', { tableId: 't1', instruction: '标红', operation: 'flag', colId: 'q1', overrideLocked: false, language: 'zh-CN', startOffset: 40, maxRowsToInspect: 80, ...spoof }, ['previewTabularBatch', 'tabular-review', 5, 't1', { instruction: '标红', operation: 'flag', colId: 'q1', overrideLocked: false, language: 'zh-CN', startOffset: 40, maxRowsToInspect: 80 }]],
    ['tabular.batchApply', { tableId: 't1', previewId: 'pv_1', overrideLocked: true, ...spoof }, ['applyTabularBatch', 'tabular-review', 5, 't1', { previewId: 'pv_1', overrideLocked: true }]],
    ['tabular.batchUndo', { tableId: 't1', batchId: 'b_1', ...spoof }, ['undoTabularBatch', 'tabular-review', 5, 't1', { batchId: 'b_1' }]],
    ['tabular.ddReport', { tableId: 't1', scope: 'red_flags', language: 'zh-CN', fileIds: ['1'], folderPath: '尽调报告', fileName: 'report.docx', includeAiSummary: false, clientPosture: '买方', transactionContext: '股权收购', materiality: '500万', cutoffDate: '2026-12-20', ...spoof }, ['generateTabularDdReport', 'tabular-review', 5, 't1', { scope: 'red_flags', language: 'zh-CN', fileIds: ['1'], folderPath: '尽调报告', fileName: 'report.docx', includeAiSummary: false, clientPosture: '买方', transactionContext: '股权收购', materiality: '500万', cutoffDate: '2026-12-20' }]],
  ]
  for (const [method, params, expected] of cases) {
    calls.length = 0
    const out = await b.request(method, params)
    assert.equal(out.ok, true, method)
    assert.deepEqual(calls, [expected], method)
  }
  const code = async (permissions, method, params) => (await bridge({ permissions, api }).b.request(method, params)).error?.code
  assert.equal(await code(['ai'], 'tabular.ask', { tableId: 't1', question: 'q' }), 'permission_denied')
  assert.equal(await code(['file_read'], 'tabular.ask', { tableId: 't1', question: 'q' }), 'permission_denied')
  assert.equal(await code(['file_read', 'ai'], 'tabular.batchApply', { tableId: 't1', previewId: 'pv_1' }), 'permission_denied')
  assert.equal(await code(['file_read'], 'tabular.batchUndo', { tableId: 't1', batchId: 'b_1' }), 'permission_denied')
  assert.equal(await code(['file_read'], 'tabular.ddReport', { tableId: 't1' }), 'permission_denied')
  assert.equal(await code(['file_write'], 'tabular.ddReport', { tableId: 't1' }), 'permission_denied')
  assert.equal(await code(['file_read', 'file_write'], 'tabular.ddReport', { tableId: 't1' }), 'permission_denied')
  assert.equal((await bridge({ permissions: ['file_write'], api }).b.request('tabular.batchUndo', { tableId: 't1', batchId: 'b_1' })).ok, true)
  assert.equal((await bridge({ permissions: ['file_read', 'file_write'], api }).b.request('tabular.ddReport', { tableId: 't1', includeAiSummary: false })).ok, true)
  assert.equal((await bridge({ permissions: ['file_read', 'file_write', 'ai'], api }).b.request('tabular.ddReport', { tableId: 't1', includeAiSummary: true })).ok, true)
  const paneSrc = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')
  assert.match(paneSrc, /\^\(docs\|extract\|tabular\)\\\./, 'PluginPane.vue must route tabular.* methods to docsBridge()')
})

// A panel must be able to tell these two from a failure it may send again by itself (dev-board#3198).
test('docs, tabular and extract calls carry maybe_processed and maintenance to the panel', async () => {
  const src = readFileSync(new URL('../../src/services/pluginDocsApi.js', import.meta.url), 'utf8')
  const call = mark => new Function('api', 'json', src.match(/^async function call\([\s\S]*?^\}/m)[0] + '\nreturn call')(
    { request: async () => { throw Object.assign(new Error('x'), mark) } }, {})
  for (const [reason, mark] of [['maybe_processed', { status: 502, maybeProcessed: true }], ['maintenance', { status: 503, maintenance: true }], ['not_found', { status: 404 }]]) {
    await assert.rejects(call(mark)('/x', 'POST', {}), { reason })
  }
})
