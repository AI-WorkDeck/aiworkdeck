// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createProjectVersionActionRunner, createProjectVersionMergeApi, versionActionMayWrite } from '../../src/utils/projectVersionAction.js'
import { protectProjectVersionEditors } from '../../src/utils/projectVersionEditors.js'
import { pendingDocumentSaveFileIds } from '../../src/utils/checkpointSaveBarrier.js'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'

const source = readFileSync(new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
let sequence = 0
function harness({ operation = 'commit', outcome = { status: 'succeeded', result: { success: true } }, status = {} } = {}) {
  const calls = [], receipts = [], withdrawn = []
  let session = 'session', executed = false
  const env = {
    createProjectVersionActionRunner, createProjectVersionMergeApi, versionActionMayWrite, protectProjectVersionEditors, pendingDocumentSaveFileIds, flushDirtyEditors,
    setGlobalOverlay: active => calls.push(active ? 'block' : 'unblock'),
    getApiBaseUrl: () => 'local', getSessionId: () => session, getCurrentUser: () => ({ id: 4 }), getCloudAccountGeneration: () => 1,
    getProjectVersionActionState: async () => ({ data: { valid: !executed, status: 'prepared', projectId: vm.projectId, operation, canContinue: true, ...(executed ? outcome : status) } }),
    executeProjectVersionAction: async () => { executed = true; calls.push('execute'); return { data: outcome } },
    announceAiChangesWithdrawn: id => withdrawn.push(id),
    getVersionStatus: async () => ({ data: { enabled: true } }),
    sendEditorResult: async (...args) => receipts.push(args),
    uni: { showLoading() {}, hideLoading() {}, $emit() {} },
  }
  const body = source.replace(/^import .*$/gm, '').replace(/^export /gm, '') + '\nreturn agentClientActionMethods'
  const methods = new Function(...Object.keys(env), body)(...Object.values(env))
  const vm = { projectId: `host-${++sequence}`, hasNamedProject: true, isClientView: false,
    leftFiles: [], rightFiles: [], _plainTextRefs: {}, _libreRefs: {}, collabRefreshToken: 0,
    $refs: { chatInterface: { currentConversationId: 'conversation' } }, $t: key => key,
    isActiveOverviewInstance: () => true, isDrawioFile: file => file.fileType === 'drawio',
    useLibreEditor: () => false, isPlainTextFile: file => file.fileType === 'txt',
    onVersionPanelStatusChanged: async () => {}, openProjectVersionPanel: () => {},
  }
  for (const [name, fn] of Object.entries(methods)) vm[name] = fn.bind(vm)
  const action = { tool: 'editor_command', action: 'project_version_action', requestId: 'request', conversationId: 'conversation',
    params: { operationId: 'operation', projectId: vm.projectId, operation } }
  return { vm, calls, receipts, withdrawn, action, switchAccount: () => { session = 'another' } }
}

test('无活动文档的项目指令走真实宿主路由并保留结构化回执', async () => {
  const h = harness()
  await h.vm.handleClientAction(h.action)
  assert.deepEqual(h.calls, ['block', 'execute', 'unblock'])
  assert.equal(h.receipts[0][2], true)
  assert.deepEqual(h.receipts[0][3], { success: true, operationId: 'operation', hostReloaded: true, message: null })
})

test('宿主先保存脏文本，完成真实重载之后才确认成功', async () => {
  const h = harness()
  const file = { id: 1, fileType: 'txt' }
  const editor = { file, dirty: true, saving: false,
    flushSave: async () => { h.calls.push('save'); editor.dirty = false; return true },
    prepareCheckpointRestore: async () => { h.calls.push('prepare'); return true },
    reloadFromBackend: async () => { h.calls.push('reload'); return true }, failCheckpointRestore: () => {},
  }
  h.vm.leftFiles.push(file); h.vm._plainTextRefs.left = editor
  await h.vm.handleClientAction(h.action)
  assert.deepEqual(h.calls, ['block', 'save', 'prepare', 'execute', 'reload', 'unblock'])
  assert.equal(h.receipts[0][3].success, true)
})

test('保存期间换账户，旧请求不执行且业务失败不丢 operationId', async () => {
  const h = harness()
  const editor = { file: { id: 1 }, dirty: true,
    flushSave: async () => { editor.dirty = false; h.switchAccount(); return true } }
  h.vm._plainTextRefs.left = editor
  await h.vm.handleClientAction(h.action)
  assert.ok(!h.calls.includes('execute'))
  assert.equal(h.receipts[0][2], true)
  assert.equal(h.receipts[0][3].operationId, 'operation')
  assert.equal(h.receipts[0][3].code, 'aiActionExpired')
})

test('会话不匹配和未关闭流程图都在保存前拒绝', async () => {
  for (const kind of ['conversation', 'diagram']) {
    const h = harness()
    if (kind === 'conversation') h.action.conversationId = 'other'
    else h.vm.leftFiles.push({ id: 2, fileType: 'drawio' })
    await h.vm.handleClientAction(h.action)
    assert.deepEqual(h.calls, [])
    assert.equal(h.receipts[0][3].success, false)
  }
})

test('dev-board#2793: a restore the lawyer confirmed reports the withdrawal once, for its own matter', async () => {
  const restored = { status: 'succeeded', result: { success: true, affectedFileIds: [4, 5] } }
  const h = harness({ operation: 'restore', outcome: restored })
  await h.vm.handleClientAction(h.action)
  await h.vm.handleClientAction(h.action) // the same command replayed after a reconnect
  assert.deepEqual(h.withdrawn, [h.vm.projectId])
  assert.equal(h.receipts[0][3].success, true)

  // the files are rewritten even if this window cannot load them again
  const stale = harness({ operation: 'restore', outcome: restored })
  stale.vm._plainTextRefs.left = { file: { id: 4 }, dirty: false, prepareCheckpointRestore: async () => true,
    reloadFromBackend: async () => false, failCheckpointRestore() {} }
  await stale.vm.handleClientAction(stale.action)
  assert.equal(stale.receipts[0][3].success, false)
  assert.deepEqual(stale.withdrawn, [stale.vm.projectId])
})

test('dev-board#2793: a restore that was not carried out, changed nothing, or is another operation reports nothing', async () => {
  const files = { success: true, affectedFileIds: [4] }
  for (const [name, options, executed] of [
    ['never approved or stopped: the server holds no prepared action', { operation: 'restore', status: { valid: false, status: 'cancelled' } }, false],
    ['cancelled by the server', { operation: 'restore', outcome: { status: 'cancelled' } }, true],
    ['failed', { operation: 'restore', outcome: { status: 'failed', result: { success: false } } }, true],
    ['no file affected', { operation: 'restore', outcome: { status: 'succeeded', result: { success: true, affectedFileIds: [] } } }, true],
    ['commit', { operation: 'commit', outcome: { status: 'succeeded', result: files } }, true],
    ['pull', { operation: 'pull', outcome: { status: 'succeeded', result: files } }, true]]) {
    const h = harness(options)
    await h.vm.handleClientAction(h.action)
    assert.equal(h.calls.includes('execute'), executed, name)
    assert.deepEqual(h.withdrawn, [], name)
  }
})
