// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 还原（复敏）出来的文件（dev-board#2801）：开关关着时照样挡住 AI，拒绝时说清楚它含有还原后的真实信息、请用脱敏后的那一份。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync, statSync } from 'node:fs'
import { restore, serialize } from '../../src/pages/project-overview/tabSnapshot.js'

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const RESTORED = 'fileTree.aiAccessRefusalRestored'
const OFF = 'fileTree.aiAccessRefusalOff'
const ZH = '这份文件含有还原后的真实信息，AI 没有读取。需要 AI 处理时，请用脱敏后的那一份。'
const EN = 'This file contains restored real information, so the AI did not read it. To have the AI work on it, use the redacted copy.'

function access() {
  const body = read('utils/aiAccess.js').replace(/^import .*$/gm, '').replace(/^export /gm, '') +
    '\nreturn { setAiBlockedFeature, aiRefusalKey, redactedCopyOf }'
  return new Function('ref', 't', 'showDialog', 'errorText', 'getAppLanguageRemote', 'getMemoryFacts', 'getMemoryFiles', 'getMemorySpaces',
    'getVaultFileCopies', 'updateProjectFileAiAccess', 'uni', body)(value => ({ value }), key => key, async () => ({}), () => '',
    async () => ({}), async () => ({}), async () => [], async () => [], async () => ({}), async () => {}, { showToast() {} })
}

test('20 个语种都有这句；中英文一字不差；不提这项功能、不带占位符', () => {
  const locales = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const mod = read(`locales/${locale}/fileTree.js`)
    const line = mod.split('\n').find(l => /^\s*"?aiAccessRefusalRestored"?:/.test(l))
    assert.ok(line, locale)
    const text = JSON.parse(line.slice(line.indexOf(':') + 1).trim().replace(/,$/, ''))
    assert.ok(text.trim().length > 0, locale)
    assert.ok(!/[{}]/.test(text), locale)
    assert.ok(!/不给 ?AI|不給 ?AI|not for the AI|kept from the AI|never sent/i.test(text), locale)
    if (locale === 'zh-CN') assert.equal(text, ZH)
    if (locale === 'en-US') assert.equal(text, EN)
  }
})

test('aiRefusalKey：关着时只有 aiBlockRestored === true 的文件用还原那句；开着时一律照旧', () => {
  const s = access()
  assert.equal(s.aiRefusalKey({ aiBlocked: true, aiBlockRestored: true }), RESTORED)
  for (const file of [undefined, null, {}, { aiBlocked: true }, { aiBlocked: true, aiBlockRestored: null }, { aiBlockRestored: 'true' }, { aiBlockRestored: 1 }]) {
    assert.equal(s.aiRefusalKey(file), OFF, JSON.stringify(file))
  }
  s.setAiBlockedFeature(true)
  assert.equal(s.aiRefusalKey({ aiBlocked: true, aiBlockRestored: true }), 'fileTree.aiAccessRefusal')
  assert.equal(s.aiRefusalKey(), 'fileTree.aiAccessRefusal')
  assert.equal(s.redactedCopyOf({ kind: 'ai_blocked_restored', detail: '9/b.docx' }), null)
})

test('对话里的 ai_blocked_restored 提示用还原那句，且不被过滤', () => {
  const chat = read('components/ChatInterface.vue')
  assert.match(chat, /case 'ai_blocked_restored': return t\('fileTree\.aiAccessRefusalRestored'\)/)
  const filter = /const shownContextNotices = \(list\) => (.*)/.exec(chat)[1]
  const shown = new Function('aiBlockedFeatureOn', `return (list) => ${filter}`)(() => false)
  assert.deepEqual(shown([{ kind: 'ai_blocked_restored', fileId: 8, name: 'a.docx' }]).map(n => n.kind), ['ai_blocked_restored'])
})

test('还原那句只在 aiAccess.js 和 ChatInterface.vue 里引用', () => {
  const hits = []
  const walk = dir => {
    for (const name of readdirSync(new URL('../../src/' + dir, import.meta.url))) {
      const path = dir + name
      if (statSync(new URL('../../src/' + path, import.meta.url)).isDirectory()) { if (path !== 'locales') walk(path + '/'); continue }
      if (/\.(js|mjs|vue|ts)$/.test(name) && read(path).includes('aiAccessRefusalRestored')) hits.push(path)
    }
  }
  walk('')
  assert.deepEqual(hits.sort(), ['components/ChatInterface.vue', 'utils/aiAccess.js'])
})

const keyOf = file => (file && file.aiBlockRestored === true ? RESTORED : OFF)
const agentSource = read('pages/project-overview/agentClientActions.js').replace(/^import .*$/gm, '')
  .replace('export function shouldFlushDocStream', 'function shouldFlushDocStream').replace('export const agentClientActionMethods = {', 'return {')
function agent(tabs) {
  const replies = [], notices = [], ran = []
  const methods = new Function('sendEditorResult', 'isDocMutatingAction', 'actionBudgetMs', 'uni', 'agentPdfExportResult', 'aiBlockedFeatureOn', 'aiRefusalKey', agentSource)(
    async (...args) => replies.push(args), () => false, () => 11000, { showToast() {} }, () => ({ success: true }), () => false, keyOf)
  const vm = { ...methods, projectId: 3, leftFiles: tabs, rightFiles: [], focusedPane: 'left', activeFileIdLeft: 8, $t: key => key,
    libreOfficeActive: true, libreOfficeExecutor: { executeCommand: async action => { ran.push(action); return { success: true } } },
    resolveLibreExecutorFileId: executor => (executor ? '8' : null) }
  vm.$refs = { chatInterface: { addContextNotice: (...args) => notices.push(args) }, fileTree: { allFiles: [] } }
  return { vm, replies, notices, ran }
}

test('编辑器里开着还原出来的文件（关着时）：回执与提示用还原那句', async () => {
  const command = { tool: 'editor_command', action: 'get_document_text', params: {}, conversationId: 'c', requestId: 'r', editorRunId: 'run' }
  const restored = agent([{ id: 8, aiBlocked: true, aiBlockRestored: true }])
  await restored.vm.handleEditorCommand(command)
  assert.deepEqual(restored.ran, [])
  assert.equal(restored.replies[0][4], RESTORED)
  assert.deepEqual(restored.notices, [[{ kind: 'ai_blocked_restored' }, 'c']])
  restored.vm._docStreamTargetFileId = 8
  assert.equal(restored.vm.docStreamBlockReason(), RESTORED)
  const plain = agent([{ id: 8, aiBlocked: true }])
  await plain.vm.handleEditorCommand(command)
  assert.equal(plain.replies[0][4], OFF)
  assert.deepEqual(plain.notices, [[{ kind: 'ai_blocked' }, 'c']])
})

const paneSource = read('components/PluginPane.vue')
const paneBody = paneSource.slice(paneSource.indexOf('<script>') + 8, paneSource.indexOf('</script>'))
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')
const rows = [{ id: 8, name: '合同_还原.docx', fileType: 'docx', aiBlocked: true, aiBlockRestored: true }, { id: 9, name: '原件.docx', fileType: 'docx', aiBlocked: true }]
function pane(editor) {
  const options = new Function('getProjectFiles', 'getFileText', 'uni', 'window', 'getAppLanguage', 'PLUGIN_DOC_ACTIONS', 'withdrawsChanges', 'aiBlockedFeatureOn', 'aiRefusalKey', paneBody)(
    async () => rows, async () => ({ data: '' }), { $on() {}, $off() {}, $emit() {} }, { addEventListener() {}, removeEventListener() {} },
    () => 'zh-CN', new Set(['get_document_text']), () => false, () => false, keyOf)
  const vm = { ...options.data(), projectId: 5, pluginId: 'demo', permissions: ['file_read', 'editor'], $refs: {}, $emit() {}, $t: (key, args) => key + (args ? ':' + args.id : ''),
    getActiveEditor: () => editor && { ...editor, executor: async () => ({}) } }
  for (const [key, fn] of Object.entries(options.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(options.computed)) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  return vm
}

test('插件：还原出来的文件读不到，拒绝用还原那句；其余标记的文件用中性那句', async () => {
  const vm = pane()
  const list = (await vm.handleCall('files.list', {})).result.files
  const read8 = await vm.handleCall('files.read', { path: list[0].path })
  const read9 = await vm.handleCall('files.read', { path: list[1].path })
  assert.deepEqual([read8.ok, read8.error.message], [false, RESTORED])
  assert.deepEqual([read9.ok, read9.error.message], [false, OFF])
  const exec = await pane({ fileId: 8, aiBlocked: true, aiBlockRestored: true }).handleCall('doc.exec', { action: 'get_document_text' })
  assert.deepEqual([exec.ok, exec.error.message], [false, RESTORED])
  const plain = await pane({ fileId: 9, aiBlocked: true }).handleCall('doc.exec', { action: 'get_document_text' })
  assert.equal(plain.error.message, OFF)
})

test('aiBlockRestored 跟着 aiBlocked 走：恢复标签、文件树刷新、插件看到的当前编辑器', () => {
  const back = flag => restore(serialize([{ id: 8, name: 'a.docx', fileType: 'docx' }], [], 8, null), {
    hasProject: true, fileExists: () => true, resolveFile: () => ({ id: 8, name: 'a.docx', aiBlocked: true, aiBlockRestored: flag }) }).leftFiles[0]
  assert.equal(back(true).aiBlockRestored, true)
  assert.ok(!back(null).aiBlockRestored)
  const page = read('pages/project-overview/project-overview.vue')
  const from = page.indexOf('\n    syncOpenTabsFromFileTree() {'), start = page.indexOf('{', from) + 1
  const sync = new Function(page.slice(start, page.indexOf('\n    },\n', start)))
  const tab = { id: 8, name: 'a.docx' }
  const run = flag => sync.call({ $refs: { fileTree: { allFiles: [{ id: 8, name: 'a.docx', aiBlocked: true, aiBlockRestored: flag }] } }, leftFiles: [tab], rightFiles: [],
    isPdfPreviewFile: () => false, syncFileTreeSelectionWithActiveTab() {} })
  run(true); assert.equal(tab.aiBlockRestored, true)
  run(null); assert.equal(tab.aiBlockRestored, false)
  assert.match(page, /aiBlocked: this\.editorHoldsAiBlockedFile\(\),\n\s+aiBlockRestored: /)
})
