// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { errorText } from '../_lib/error-text.mjs'
// Sources are evaluated with new Function (global scope): give them the real X-S1 toast-text helper.
globalThis.errorText = errorText
const source = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const body = source.slice(source.indexOf('    insertAiMessageToDoc(message) {') >= 0 ? source.indexOf('    insertAiMessageToDoc(message) {') : source.indexOf('    async insertAiMessageToDoc(message) {'), source.indexOf('    async applyAiMessageToSelection(message) {'))
const notices = []
const insert = new Function('uni', 'markdownToPlainText', `return ({${body}}).insertAiMessageToDoc`)({showToast: x => notices.push(x)}, x => x)
const refused = []
function vm(executeCommand) { return { libreOfficeActive: true, libreOfficeExecutor: {executeCommand}, $t: k => k, notifyDocMutated() {}, insertPlainTextToWps: () => assert.fail('Markdown must not use plain text insertion'),
  resolveLibreExecutorFileId: () => 7, notifyDocEditFailed: (...args) => refused.push(args) } }
test('AI markdown table reaches rich writer unchanged and flushes the final table', async () => {
  const calls = []; const text = '# 标题\n\n| 证据 | 依据 |\n| --- | --- |\n| **书证** | 卷一 |'
  await insert.call(vm(async (action, params) => {calls.push([action, params]); return {success:true}}), {content:text})
  assert.deepEqual(calls, [['stream_insert', {text, complete: true}]])
})
test('failed table flush never reports insertion success: the V01 notice, not the worker text (dev-board#2344)', async () => {
  notices.length = 0; refused.length = 0
  const reply = {success:false,message:'doc_start_stream 仅支持 Word 文档'}
  await insert.call(vm(async () => reply), {content:'| A | B |'})
  assert.deepEqual(refused, [['stream_insert', reply, 'user', 7]])
  assert.ok(!notices.some(n => n.icon === 'success'))
  assert.ok(!notices.some(n => String(n.title).includes('仅支持')), 'no worker text in a toast')
})
test('no active document does not issue a write', async () => {
  const host = vm(() => assert.fail('no active target')); host.libreOfficeActive = false
  await insert.call(host, {content:'text'})
})

test('a live Agent stream prevents mixing an older answer into its table', async () => {
  const host = vm(() => assert.fail('must not interrupt an active document stream'))
  host.$refs = { chatInterface: { menuState: () => ({aiRunning: true}) } }
  await insert.call(host, {content:'old answer'})
})

test('selection replacement reports a native refusal instead of claiming success', async () => {
  const method = source.slice(source.indexOf('    async applyAiMessageToSelection(message) {'), source.indexOf('    onPluginAddFileToAi(request) {'))
  const replace = new Function('uni', 'markdownToPlainText', `return ({${method}}).applyAiMessageToSelection`)({ showToast: value => notices.push(value) }, value => value)
  for (const result of [null, { success: false, message: 'Document is readonly' }]) {
    notices.length = 0; refused.length = 0
    await replace.call(vm(async action => action === 'get_selection' ? { success: true, text: '选中原文' } : result), { content: '替换文字' })
    assert.deepEqual(refused, [['replace_selection', result, 'user', 7]])
    assert.ok(!notices.some(value => value.icon === 'success'))
  }
})

test('variable panel bridge: a refused var_* shows the worker text only in its own language (dev-board#2344)', async () => {
  const { workerText } = await import('../../src/utils/editNotApplied.js')
  const method = source.slice(source.indexOf('    getLibreVariableBridge() {'), source.indexOf('    // --- 文件选择/上传 ---'))
  const make = new Function('workerText', `return ({${method}}).getLibreVariableBridge`)(workerText)
  const page = (locale, reply) => ({ libreOfficeActive: true, libreOfficeExecutor: { executeCommand: async () => reply }, $t: (k) => k, $i18n: { locale } })
  const zhReply = { success: false, message: '没有找到字段' }
  for (const [name, args, key] of [['listVariableFields', [], 'workbench.varListFailed'], ['insertTextWithDocumentField', ['v', 'project', 'x'], 'workbench.varInsertFailed'],
    ['updateDocumentField', ['f1', 'v'], 'workbench.varUpdateFailed'], ['syncAllDocumentFields', [() => 'v'], 'workbench.varListFailed']]) {
    const en = make.call(page('en-US', zhReply))
    await assert.rejects(() => en[name](...args), (e) => e.message === key, `${name} en`)
    const zh = make.call(page('zh-CN', zhReply))
    await assert.rejects(() => zh[name](...args), (e) => e.message === '没有找到字段', `${name} zh`)
  }
})

test('AI stream failure reason: the worker text only in the UI language, else the localized reason', () => {
  const actions = readFileSync(new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
  const start = actions.indexOf('    _docStreamWorkerText(result, key, zhFallback) {')
  const end = actions.indexOf('    docStreamFailureReason(payload) {')
  const helper = new Function(`return ({${actions.slice(start, end)}})._docStreamWorkerText`)()
  const host = (locale) => ({ $i18n: { locale }, _docStreamText: (key) => 'L:' + key })
  const zhReply = { success: false, error: 'stream_flush 失败：表格未闭合' }
  assert.equal(helper.call(host('en-US'), zhReply, 'docStreamReasonFlushFailed', 'x'), 'L:docStreamReasonFlushFailed')
  assert.equal(helper.call(host('zh-CN'), zhReply, 'docStreamReasonFlushFailed', 'x'), zhReply.error)
  assert.equal(helper.call(host('en-US'), { message: 'Table not closed' }, 'docStreamReasonFlushFailed', 'x'), 'Table not closed')
  assert.equal(helper.call(host('de-DE'), { message: 'Table not closed' }, 'docStreamReasonFlushFailed', 'x'), 'L:docStreamReasonFlushFailed')
  assert.equal(helper.call(host('en-US'), null, 'docStreamReasonInsertFailed', 'x'), 'L:docStreamReasonInsertFailed')
})
