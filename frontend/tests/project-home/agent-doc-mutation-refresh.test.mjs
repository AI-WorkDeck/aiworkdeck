// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import * as checkpointBarriers from '../../src/utils/checkpointSaveBarrier.js'
// LibreOfficeEditor 的纯函数依赖一并注入（ownBlankDraft：dev-board#1910 自己的空白稿不开修订）
import * as ownBlankDraft from '../../src/utils/ownBlankDraft.js'
const barriers = { ...checkpointBarriers, ...ownBlankDraft }
// dev-board#460：Agent 在文档里写完内容后，编辑器工具条上的「修订 / 批注 / 底稿」
// 计数不立即刷新，切一次标签页才更新。
//
// 病灶：审阅面板唯一的刷新信号是引擎广播的 modified 边沿（editor-main.js 里
// 500ms 前沿节流、没有尾随），这条信号服务的是自动保存，**刻意做成有损**——
// 一批写入的最后一次 modified 落在节流窗口里就永久丢弃。宿主这边其实握着一个
// 无损接缝：AI 的每条编辑命令都是宿主自己发出去的，命令返回 = 这一笔写完了。
// 本用例锁住这条接缝真的被接上：写入类命令跑完（以及流式落字收尾之后）宿主
// 广播 awd:doc-mutated，编辑器实例据此给自己开着的审阅面板 bump 一次 refreshKey。
//
// 加载方式同 doc-stream-agent-author.test.mjs / libre-editor-retry-reentrancy.test.mjs：
// @/ 别名 import 进不来，抠出 <script> 主体 new Function 求值，外部符号用形参喂。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSerialQueue } from '../../src/utils/asyncSerialize.js'
import { loadBudgetMs, isEncryptedOoxml } from '../../src/utils/editorLoadFailure.js'
import { DOC_MUTATED_EVENT, DOC_EDIT_FAILED_EVENT, DOC_MUTATED_DEBOUNCE_MS, isDocMutatingAction, isDocEditAction } from '../../src/utils/docEvents.js'
import { createAuthorNameResolver } from '../../src/utils/editorAuthor.js'
import { workerText } from '../../src/utils/editNotApplied.js'

const ACTIONS_SRC = readFileSync(
  new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
const EDITOR_SRC = readFileSync(
  new URL('../../src/components/LibreOfficeEditor.vue', import.meta.url), 'utf8')

function loadActionMethods(uni) {
  const body = ACTIONS_SRC
    .replace(/^import .*$/gm, '')
    .replace(/export function shouldFlushDocStream/, 'function shouldFlushDocStream')
    .replace(/export const agentClientActionMethods = \{/, 'return {')
  const factory = new Function(...Object.keys(barriers),
    'sendEditorResult', 'getFileDetail', 'createSerialQueue', 'uni',
    'DOC_MUTATED_EVENT', 'DOC_MUTATED_DEBOUNCE_MS', 'isDocMutatingAction', 'DOC_EDIT_FAILED_EVENT', 'isDocEditAction', body)
  return factory(...Object.values(barriers), async () => {}, async () => null, createSerialQueue, uni,
    DOC_MUTATED_EVENT, DOC_MUTATED_DEBOUNCE_MS, isDocMutatingAction, DOC_EDIT_FAILED_EVENT, isDocEditAction)
}

function loadEditorMethods() {
  const body = EDITOR_SRC.slice(EDITOR_SRC.indexOf('<script>') + 8, EDITOR_SRC.indexOf('</script>'))
    .replace(/^import OfficeNavigation .*$/m, 'const OfficeNavigation = {}')
    .replace(/^import .*$/gm, '')
    .replace(/export default \{/, 'return {')
  const factory = new Function(...Object.keys(barriers),
    'getFileBytesUrl', 'getCurrentUser', 'createRelayExecutor',
    'webviewTransport', 'iframeTransport', 'ReviewPanel', 'EditorToolbar', 'EvidenceStaleBar',
    'getAuthHeaders', 'host', 'DOC_MUTATED_EVENT', 'createAuthorNameResolver', 'loadBudgetMs', 'isEncryptedOoxml', body)
  return factory(...Object.values(barriers), (id) => '/download/' + id, () => ({ name: '测试用户' }),
    null, null, null, null, null, null, null, null, DOC_MUTATED_EVENT,
    createAuthorNameResolver, loadBudgetMs, isEncryptedOoxml).methods
}

// ---- 宿主发信端（project-overview 的 AI 指令路由）----

function makeUni(events) {
  return {
    showToast: (o) => { events.push({ name: 'toast', payload: o }) },
    $emit: (name, payload) => { events.push({ name, payload }) },
  }
}

function makeVm(events, execResult) {
  const uni = makeUni(events)
  const vm = {
    projectId: 1,
    libreOfficeActive: true,
    libreOfficeExecutor: {
      executeCommand: async () => (execResult || { success: true }),
    },
    resolveLibreExecutorFileId: () => 7,
    _docStreamTargetFileId: 7,
    $refs: {},
    $t: (k) => k,
  }
  for (const [k, fn] of Object.entries(loadActionMethods(uni))) vm[k] = fn.bind(vm)
  return vm
}

const settle = () => new Promise((r) => setTimeout(r, DOC_MUTATED_DEBOUNCE_MS + 80))
const mutated = (events) => events.filter((e) => e.name === DOC_MUTATED_EVENT)

test('写入类命令跑完，宿主广播一次 awd:doc-mutated（面板据此重读清单）', async () => {
  const events = []
  const vm = makeVm(events)
  await vm.handleEditorCommand({ action: 'find_replace', params: { findText: '甲', replaceText: '乙' }, requestId: 'r1', conversationId: 'c1' })
  await settle()
  const hits = mutated(events)
  assert.equal(hits.length, 1, 'AI 写完一笔，宿主没有告诉编辑器——面板只能等有损的 modified 边沿')
  assert.equal(hits[0].payload.fileId, 7, '要带上写的是哪份文档，否则保活池里别的实例也会跟着重读')
})

test('一批命令只广播一次（300ms 防抖，别让每条 doc_* 各打一轮读命令）', async () => {
  const events = []
  const vm = makeVm(events)
  for (const a of ['replace_nth_match', 'insert_at_cursor', 'add_comment']) {
    await vm.handleEditorCommand({ action: a, params: {}, requestId: 'r', conversationId: 'c' })
  }
  await settle()
  assert.equal(mutated(events).length, 1)
})

test('只读命令不广播（读正文 / 挪光标不改内容，重读清单是白费的往返）', async () => {
  const events = []
  const vm = makeVm(events)
  for (const a of ['get_document_text', 'find_text_locations', 'get_ui_state']) {
    await vm.handleEditorCommand({ action: a, params: {}, requestId: 'r', conversationId: 'c' })
  }
  await settle()
  assert.equal(mutated(events).length, 0)
})

test('命令失败不广播（什么都没写成，别去打无谓的读命令）', async () => {
  const events = []
  const vm = makeVm(events, { success: false, message: 'match index out of range' })
  await vm.handleEditorCommand({ action: 'replace_nth_match', params: {}, requestId: 'r', conversationId: 'c' })
  await settle()
  assert.equal(mutated(events).length, 0)
})

test('V01：AI 的写入没生效要告诉编辑器；前一笔成功的刷新先发，不会晚到把提示收走；读不出来不算', async () => {
  const events = []
  let reply = { success: true }
  const vm = makeVm(events)
  vm.libreOfficeExecutor.executeCommand = async () => reply
  const run = (action) => vm.handleEditorCommand({ action, params: {}, requestId: 'r', conversationId: 'c' })
  await run('insert_at_cursor')
  reply = { success: false, code: 'EDIT_SPANS_CELLS', error: 'x' }
  await run('find_replace')
  await settle()
  assert.deepEqual(events.map((e) => e.name), [DOC_MUTATED_EVENT, DOC_EDIT_FAILED_EVENT])
  assert.deepEqual(events[1].payload, { fileId: 7, result: reply, source: 'ai' })
  for (const read of ['sheet_read_range', 'sheet_get_overview', 'slide_table_read', 'slide_get_page', 'sheet_search', 'table_read', 'slide_count', 'doc_audit_structure', 'sheet_select_range']) await run(read)
  await settle()
  assert.equal(events.length, 2, 'a failed read is not a failed edit')
  for (const w of ['find_replace', 'sheet_write_cells', 'sheet_set_borders', 'slide_set_layout', 'resolve_revision', 'add_comment', 'set_page_setup']) assert.ok(isDocEditAction(w), w)
})

test('AI 把表格改坏了又放不回原样：文档变了要刷新，也要在编辑器里说清；给后端的仍算改过，才有撤销入口', async () => {
  const events = []
  const reply = { success: true, code: 'TABLE_CHANGE_PARTIAL', incomplete: true, detail: { before: '5 × 3', after: '4 × 2', lost: '会议设备' }, error: 'x' }
  const vm = makeVm(events, reply)
  await vm.handleEditorCommand({ action: 'table_delete_row', params: {}, requestId: 'r', conversationId: 'c' })
  await settle()
  assert.deepEqual(events.map((e) => e.name), [DOC_MUTATED_EVENT, DOC_EDIT_FAILED_EVENT])
  assert.deepEqual(events[1].payload, { fileId: 7, result: reply, source: 'ai' })
})

test('流式落字收尾（doc_stream_end）之后同样广播——整篇起草走的正是这一路', async () => {
  const events = []
  const vm = makeVm(events)
  await vm.handleDocStreamEnd()
  await settle()
  assert.equal(mutated(events).length, 1)
})

// ---- 编辑器收信端（LibreOfficeEditor）----

const METHODS = loadEditorMethods()

function makeEditorVm(extra) {
  const vm = Object.assign({
    file: { id: 7, name: '意见书.docx', fileType: 'docx', fileSize: 4096 },
    ready: true,
    reviewOpen: true,
    reviewRefreshKey: 0,
    uiRefreshKey: 0,
    docLoadFailed: false,
    appendLog() {},
  }, extra || {})
  vm.onDocMutatedEvent = METHODS.onDocMutatedEvent.bind(vm)
  return vm
}

test('收到 awd:doc-mutated 且是自己这份文档：面板 refreshKey 自增', () => {
  const vm = makeEditorVm()
  vm.onDocMutatedEvent({ fileId: 7 })
  assert.equal(vm.reviewRefreshKey, 1)
})

test('同文件 AI 完成刷新覆盖此前 modified 排队的审阅刷新', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const vm = makeEditorVm({ scheduleAutoSave() {}, scheduleAnchorCheck() {} })
  METHODS.onDocModified.call(vm)
  t.mock.timers.tick(300)
  vm.onDocMutatedEvent({ fileId: 7 })
  assert.equal(vm.reviewRefreshKey, 1, 'AI 完成后立即刷新')
  t.mock.timers.tick(1000)
  assert.equal(vm.reviewRefreshKey, 1, '先前 modified 不应再重读同一批修订与批注')
})

test('异文档 AI 完成通知不取消本文件已排队的审阅刷新', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const vm = makeEditorVm({ scheduleAutoSave() {}, scheduleAnchorCheck() {} })
  METHODS.onDocModified.call(vm)
  vm.onDocMutatedEvent({ fileId: 8 })
  assert.equal(vm.reviewRefreshKey, 0)
  t.mock.timers.tick(1000)
  assert.equal(vm.reviewRefreshKey, 1, '本文件的 modified 仍必须刷新')
})

test('AI 完成刷新之后的新 modified 仍安排一次审阅刷新', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const vm = makeEditorVm({ scheduleAutoSave() {}, scheduleAnchorCheck() {} })
  METHODS.onDocModified.call(vm)
  vm.onDocMutatedEvent({ fileId: 7 })
  t.mock.timers.tick(1000)
  assert.equal(vm.reviewRefreshKey, 1)
  METHODS.onDocModified.call(vm)
  t.mock.timers.tick(999)
  assert.equal(vm.reviewRefreshKey, 1)
  t.mock.timers.tick(1)
  assert.equal(vm.reviewRefreshKey, 2, '去重不能吞掉后续人工编辑')
})

test('别人那份文档的写入不刷自己（保活池里同时挂着好几个实例）', () => {
  const vm = makeEditorVm()
  vm.onDocMutatedEvent({ fileId: 8 })
  assert.equal(vm.reviewRefreshKey, 0)
})

test('面板没开就不刷（面板是 v-if，没挂载时重读纯属浪费 office 线程）', () => {
  const vm = makeEditorVm({ reviewOpen: false })
  vm.onDocMutatedEvent({ fileId: 7 })
  assert.equal(vm.reviewRefreshKey, 0)
})

test('换文档（版本退回 / 检查点恢复 / AI 直改文件）之后，面板也要重读', async () => {
  const vm = Object.assign(makeEditorVm(), {
    _docLoadSeq: 0,
    docKind: 'writer',
    fetchDocumentBytes: async () => new ArrayBuffer(4096),
    bootMilestone() {},
    executor: { executeCommand: async () => ({ success: true, kind: 'writer' }) },
  })
  vm.loadDocument = METHODS.loadDocument.bind(vm)
  vm.startBaselineVerdict = METHODS.startBaselineVerdict.bind(vm)
  vm.dropBaselineVerdict = METHODS.dropBaselineVerdict.bind(vm)
  vm.checkBaseline = METHODS.checkBaseline.bind(vm)
  const loaded = await vm.loadDocument()
  assert.equal(loaded, true)
  assert.equal(vm.uiRefreshKey, 1, '工具栏一直是刷的')
  assert.equal(vm.reviewRefreshKey, 1, '换了文档，面板还端着上一份的修订清单')
})

test('V01 follow-up: chat-side inserts and replace report a refused edit through the editor notice as the user\'s own edit', () => {
  const events = []
  const vm = makeVm(events)
  const reply = { success: false, message: '无效的区域: 受保护' }
  vm.notifyDocEditFailed('insert_image', reply, 'user')
  assert.deepEqual(events.at(-1), { name: DOC_EDIT_FAILED_EVENT, payload: { fileId: 7, result: reply, source: 'user' } })
  // The editor shows it as a user edit (title "did not apply"), not "The AI change did not apply".
  const shown = []
  const ed = makeEditorVm({ showEditNotApplied: (r, o) => shown.push([r, o]) })
  METHODS.onDocEditFailed.call(ed, { fileId: 7, result: reply, source: 'user' })
  METHODS.onDocEditFailed.call(ed, { fileId: 7, result: reply })
  assert.deepEqual(shown.map(([, o]) => o.source), ['user', 'ai'])
  // No chat-side path toasts the worker's raw message any more (it can be Chinese in any UI language).
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  for (const action of ['insert_at_cursor', 'insert_image', 'insert_link_with_bookmark', 'replace_selection', 'stream_insert']) {
    const at = page.indexOf(`executeCommand('${action}'`)
    assert.ok(at > 0, action)
    // the target document is resolved before the command runs, so a tab switch meanwhile does not move the notice
    assert.match(page.slice(page.lastIndexOf('\n', page.lastIndexOf('\n', at) - 1), at), /const fileId = this\.resolveLibreExecutorFileId\(/, action)
    const next = page.slice(at, at + 400).split('\n').slice(1, 4).join('\n')
    assert.match(next, new RegExp(`notifyDocEditFailed\\('${action}', \\w+, 'user', fileId\\)`), action)
    assert.doesNotMatch(next, /throw new Error\(.*(message|error)/, action)
  }
  // no worker text thrown for the variable panel either
  assert.doesNotMatch(page, /throw new Error\(\(l?r && l?r\.message\)/)
})

test('V01 follow-up: with no editor to own it, a refused edit still says so (toast), never silence', () => {
  const events = []
  const vm = makeVm(events)
  vm.notifyDocEditFailed('stream_insert', { success: false, message: 'doc_start_stream 仅支持 Word 文档' }, 'user', null)
  assert.deepEqual(events, [{ name: 'toast', payload: { title: 'editor.notApplied.title', icon: 'none' } }])
})

test('workerText: a worker message only in its own language, else the fallback', () => {
  assert.equal(workerText({ message: '无效的区域' }, 'fallback', 'zh-CN'), '无效的区域')
  assert.equal(workerText({ message: '无效的区域' }, 'fallback', 'en-US'), 'fallback')
  assert.equal(workerText({ message: 'Invalid range' }, 'fallback', 'en-US'), 'Invalid range')
  assert.equal(workerText({ message: 'Invalid range' }, 'fallback', 'de-DE'), 'fallback')
  assert.equal(workerText(null, 'fallback', 'zh-CN'), 'fallback')
})
