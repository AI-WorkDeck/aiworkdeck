// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「不给 AI 看」的功能开关（dev-board#2801）：关着时界面上看不到它、也不提它；已有的标记照样挡住 AI，只换中性说法。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const ref = value => ({ value })

function load(fetcher = async () => ({})) {
  const calls = { dialogs: [], writes: [], fetches: 0 }
  const body = read('utils/aiAccess.js').replace(/^import .*$/gm, '').replace(/^export /gm, '') +
    '\nreturn { aiBlockedFeatureOn, setAiBlockedFeature, loadAiBlockedFeature, aiRefusalKey, changeAiAccess, askGuessedFiles, redactedCopyOf }'
  const api = new Function('ref', 't', 'showDialog', 'errorText', 'getAppLanguageRemote', 'getMemoryFacts', 'getMemoryFiles', 'getMemorySpaces',
    'getVaultFileCopies', 'updateProjectFileAiAccess', 'uni', body)(
    ref, key => key, async options => { calls.dialogs.push(options); return { confirm: true } }, (_e, fallback) => fallback,
    async () => { calls.fetches++; return fetcher() }, async () => ({}), async () => [], async () => [], async () => ({ same: [], maybe: [] }),
    async (...args) => { calls.writes.push(args) }, { showToast() {} })
  return { ...api, calls }
}

test('开关默认关着，只有 true 才算开', () => {
  const s = load()
  assert.equal(s.aiBlockedFeatureOn(), false)
  for (const [value, on] of [[true, true], ['true', false], [1, false], [null, false], [true, true], [false, false]]) {
    s.setAiBlockedFeature(value)
    assert.equal(s.aiBlockedFeatureOn(), on, String(value))
  }
})

test('从 /api/app/language 读一次；读不到就保持关着', async () => {
  const on = load(async () => ({ code: 0, language: 'zh-CN', aiBlockedFiles: true }))
  await Promise.all([on.loadAiBlockedFeature(), on.loadAiBlockedFeature()])
  assert.equal(on.aiBlockedFeatureOn(), true)
  assert.equal(on.calls.fetches, 1)
  const nested = load(async () => ({ data: { aiBlockedFiles: true } }))
  await nested.loadAiBlockedFeature()
  assert.equal(nested.aiBlockedFeatureOn(), true)
  const failed = load(async () => { throw new Error('offline') })
  await failed.loadAiBlockedFeature()
  assert.equal(failed.aiBlockedFeatureOn(), false)
  const old = load(async () => ({ language: 'zh-CN' }))
  await old.loadAiBlockedFeature()
  assert.equal(old.aiBlockedFeatureOn(), false)
})

test('关着时：不问、不改、不指向脱敏副本，拒绝用中性的那句', async () => {
  const s = load()
  assert.equal(await s.changeAiAccess({ projectId: 1, file: { id: 7, name: 'a.docx' }, blocked: true, copy: { id: 9, name: 'b.docx' } }), false)
  assert.equal(await s.askGuessedFiles({ projectId: 1, files: [{ id: 7, name: 'a.docx', aiBlocked: true, aiBlockGuessed: true }] }), false)
  assert.deepEqual([s.calls.dialogs, s.calls.writes], [[], []])
  assert.equal(s.redactedCopyOf({ kind: 'ai_blocked', detail: '9/b.docx' }), null)
  assert.equal(s.aiRefusalKey(), 'fileTree.aiAccessRefusalOff')
  s.setAiBlockedFeature(true)
  assert.equal(s.aiRefusalKey(), 'fileTree.aiAccessRefusal')
  assert.deepEqual(s.redactedCopyOf({ kind: 'ai_blocked', detail: '9/b.docx' }), { id: '9', name: 'b.docx' })
})

const agentSource = read('pages/project-overview/agentClientActions.js').replace(/^import .*$/gm, '')
  .replace('export function shouldFlushDocStream', 'function shouldFlushDocStream').replace('export const agentClientActionMethods = {', 'return {')

test('关着时：编辑器里开着已标记的文件，照样拦，但回执与提示不提这项功能', async () => {
  const replies = [], notices = [], ran = []
  const methods = new Function('sendEditorResult', 'isDocMutatingAction', 'actionBudgetMs', 'uni', 'agentPdfExportResult', 'aiBlockedFeatureOn', 'aiRefusalKey', agentSource)(
    async (...args) => replies.push(args), () => false, () => 11000, { showToast() {} }, () => ({ success: true }), () => false, () => 'fileTree.aiAccessRefusalOff')
  const vm = { ...methods, projectId: 3, leftFiles: [{ id: 8, aiBlocked: true }], rightFiles: [], focusedPane: 'left', activeFileIdLeft: 8, $t: key => key,
    libreOfficeActive: true, libreOfficeExecutor: { executeCommand: async action => { ran.push(action); return { success: true } } },
    resolveLibreExecutorFileId: executor => (executor ? '8' : null) }
  vm.$refs = { chatInterface: { addContextNotice: (...args) => notices.push(args) },
    fileTree: { allFiles: [{ id: 8, aiBlocked: true, aiRedactedFileId: 9 }, { id: 9, name: '合同_脱敏.docx' }] } }
  await vm.handleEditorCommand({ tool: 'editor_command', action: 'get_document_text', params: {}, conversationId: 'c', requestId: 'r', editorRunId: 'run' })
  assert.deepEqual(ran, [])
  assert.equal(replies[0][4], 'fileTree.aiAccessRefusalOff')
  assert.deepEqual(notices, [[{ kind: 'ai_blocked' }, 'c']])
  vm._docStreamTargetFileId = 8
  assert.equal(vm.docStreamBlockReason(), 'fileTree.aiAccessRefusalOff')
})

test('界面上的入口、角标、提示都看开关', () => {
  const tree = read('components/FileTree.vue')
  assert.match(tree, /v-if="aiBlockedOn\(\) && contextMenu\.targetItem && !isContextMulti\(\)/)
  assert.equal((tree.match(/v-if="aiBlockedOn\(\) && !item\.isFolder && item\.aiBlocked/g) || []).length, 2)
  assert.match(tree, /loadAiBlockedFeature\(\)/)
  const chat = read('components/ChatInterface.vue')
  assert.match(chat, /case 'ai_blocked': return t\(aiBlockedFeatureOn\(\) \? 'fileTree\.aiAccessChatNotice' : 'fileTree\.aiAccessChatNoticeOff', \{ name \}\)/)
  assert.match(chat, /t\(aiBlockedFeatureOn\(\) \? 'chat\.restartAiBlocked' : 'chat\.restartAiBlockedOff'\)/)
  // 关着时重启续跑被拦的弹窗也要有标题，只是不提这项功能
  assert.match(chat, /title: t\(aiBlockedFeatureOn\(\) \? 'fileTree\.aiAccessBlock' : 'chat\.restartAiBlockedOffTitle'\)/)
  assert.match(read('composables/useVersionActions.js'), /aiBlockedCount > 0 && aiBlockedFeatureOn\(\)/)
  assert.match(read('components/PluginPane.vue'), /aiBlockedFeatureOn\(\) \? 'fileTree\.aiAccessHiddenName' : 'fileTree\.aiAccessHiddenNameOff'/)
  assert.match(read('components/vault/VaultSaveDialog.vue'), /vault\.localAiOriginalOff/)
  assert.match(read('pages/project-overview/project-overview.vue'), /askAiAccessAfterRedaction[^\n]*\{\n\s+if \(!aiBlockedFeatureOn\(\)\) return/)
  assert.match(read('App.vue'), /setAiBlockedFeature\(/)
})

test('关着时用的几句，20 个语种都有，且都不提这项功能', () => {
  const locales = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    for (const [ns, key, param] of [['fileTree', 'aiAccessRefusalOff'], ['fileTree', 'aiAccessHiddenNameOff', '{id}'], ['fileTree', 'aiAccessChatNoticeOff', '{name}'],
      ['chat', 'restartAiBlockedOff'], ['chat', 'restartAiBlockedOffTitle'], ['vault', 'localAiOriginalOff']]) {
      const line = read(`locales/${locale}/${ns}.js`).split('\n').find(l => new RegExp(`^\\s*"?${key}"?:`).test(l))
      assert.ok(line, `${locale} ${ns}.${key}`)
      if (param) assert.ok(line.includes(param), `${locale} ${ns}.${key} ${param}`)
      assert.ok(!/不给 ?AI|not for the AI|kept from the AI/.test(line), `${locale} ${ns}.${key}`)
    }
  }
})
