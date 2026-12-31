// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「不给 AI 看」的文件（dev-board#2801）：编辑器里开着它时 AI 与插件都读不到、改不了；插件的文件清单不带它的名字。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { toPluginLink } from '../../src/utils/pluginEvidence.js'
import { restore, serialize } from '../../src/pages/project-overview/tabSnapshot.js'

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const PARTY = '青禾示例有限公司'
const REFUSED = 'fileTree.aiAccessRefusal'

const agentSource = read('pages/project-overview/agentClientActions.js').replace(/^import .*$/gm, '')
  .replace('export function shouldFlushDocStream', 'function shouldFlushDocStream').replace('export const agentClientActionMethods = {', 'return {')
function agent(fileId, tabs) {
  const ran = [], replies = [], notices = []
  const methods = new Function('sendEditorResult', 'isDocMutatingAction', 'actionBudgetMs', 'uni', 'agentPdfExportResult', 'aiBlockedFeatureOn', 'aiRefusalKey', agentSource)(
    async (...args) => replies.push(args), () => false, () => 11000, { showToast() {} }, () => ({ success: true }), () => true, () => REFUSED)
  const vm = { ...methods, projectId: 3, leftFiles: tabs, rightFiles: [], focusedPane: 'left', activeFileIdLeft: fileId, $t: key => key, libreOfficeActive: true,
    libreOfficeExecutor: { executeCommand: async action => { ran.push(action); return { success: true, text: PARTY, bytes: new Uint8Array(1) } } },
    resolveLibreExecutorFileId: executor => (executor ? String(fileId) : null) }
  vm.$refs = { chatInterface: { addContextNotice: (...args) => notices.push(args) } }
  // 用户点发送时开着的就是这一份
  vm.noteAgentTurnFile({ action: 'agent_turn_sent', conversationId: 'c', requestId: 'sent', fileId })
  return { vm, ran, replies, notices }
}

for (const [name, actions] of Object.entries({
  Word: ['get_document_text', 'replace_paragraph', 'export_pdf'],
  Excel: ['sheet_get_overview', 'sheet_set_cells'],
  PPT: ['slide_get_overview', 'slide_set_text'],
})) {
  test('编辑器里开着不给 AI 看的文件：命令读不到也改不了，' + name, async () => {
    for (const action of actions) {
      const command = { tool: 'editor_command', action, params: {}, conversationId: 'c', requestId: 'r', editorRunId: 'run' }
      const kept = agent(8, [{ id: 5 }, { id: 8, name: PARTY + '.docx', aiBlocked: true }])
      await kept.vm.handleEditorCommand(command)
      assert.deepEqual(kept.ran, [], action)
      assert.deepEqual([kept.replies.length, kept.replies[0][2], kept.replies[0][4]], [1, false, REFUSED])
      assert.deepEqual(kept.notices, [[{ kind: 'ai_blocked' }, 'c']])
      assert.ok(!JSON.stringify(kept.replies).includes(PARTY))
      // 命令指着别的文档、律师中途切到了原件：同样拦
      const switched = agent(8, [{ id: 5 }, { id: 8, aiBlocked: true }])
      await switched.vm.handleEditorCommand({ ...command, targetFileId: 5 })
      assert.deepEqual([switched.ran, switched.replies[0][2]], [[], false])
      // 改回来，或开着的是别的文件：照常
      for (const tabs of [[{ id: 8, aiBlocked: false }], [{ id: 8 }, { id: 9, aiBlocked: true }]]) {
        const open = agent(8, tabs)
        await open.vm.handleEditorCommand(command)
        assert.deepEqual([open.ran, open.notices], [[action], []], action)
      }
    }
  })
}

test('流式写入不落到不给 AI 看的文件上', () => {
  const kept = agent(8, [{ id: 8, aiBlocked: true }])
  kept.vm._docStreamTargetFileId = 8
  assert.equal(kept.vm.docStreamBlockReason(), REFUSED)
  const open = agent(8, [{ id: 8 }])
  open.vm._docStreamTargetFileId = 8
  assert.equal(open.vm.docStreamBlockReason(), null)
})

test('标记跟着文件走：恢复标签和文件树刷新都更新它', () => {
  const back = aiBlocked => restore(serialize([{ id: 8, name: 'a.docx', fileType: 'docx' }], [], 8, null), {
    hasProject: true, fileExists: () => true, resolveFile: () => ({ id: 8, name: 'a.docx', aiBlocked }) }).leftFiles[0]
  assert.equal(back(true).aiBlocked, true)
  assert.ok(!back(null).aiBlocked)
  const page = read('pages/project-overview/project-overview.vue')
  const from = page.indexOf('\n    syncOpenTabsFromFileTree() {'), start = page.indexOf('{', from) + 1
  const sync = new Function(page.slice(start, page.indexOf('\n    },\n', start)))
  const tab = { id: 8, name: 'a.docx' }
  const run = aiBlocked => sync.call({ $refs: { fileTree: { allFiles: [{ id: 8, name: 'a.docx', aiBlocked }] } }, leftFiles: [tab], rightFiles: [],
    isPdfPreviewFile: () => false, syncFileTreeSelectionWithActiveTab() {} })
  run(true); assert.equal(tab.aiBlocked, true)
  run(null); assert.equal(tab.aiBlocked, false)
})

const paneSource = read('components/PluginPane.vue')
const paneBody = paneSource.slice(paneSource.indexOf('<script>') + 8, paneSource.indexOf('</script>'))
  .replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export\s+default/, 'return')
const rows = [{ id: 7, name: '合同', isFolder: true }, { id: 8, parentId: 7, name: PARTY + '.docx', fileType: 'docx', aiBlocked: true }, { id: 9, parentId: 7, name: '合同_脱敏.docx', fileType: 'docx' }]
function pane(editor) {
  const texts = [], ran = [], opened = []
  const options = new Function('getProjectFiles', 'getFileText', 'uni', 'window', 'getAppLanguage', 'PLUGIN_DOC_ACTIONS', 'withdrawsChanges', 'aiBlockedFeatureOn', 'aiRefusalKey', paneBody)(
    async () => rows, async id => { texts.push(id); return { data: '正文' } }, { $on() {}, $off() {}, $emit: (...args) => opened.push(args) },
    { addEventListener() {}, removeEventListener() {} }, () => 'zh-CN', new Set(['get_document_text']), () => false, () => true, () => REFUSED)
  const vm = { ...options.data(), projectId: 5, pluginId: 'demo', permissions: ['file_read', 'editor'], $refs: {}, $emit() {}, $t: (key, args) => key + (args ? ':' + args.id : ''),
    getActiveEditor: () => editor && { ...editor, executor: async action => { ran.push(action); return { text: PARTY } } } }
  for (const [key, fn] of Object.entries(options.methods)) vm[key] = fn.bind(vm)
  for (const [key, fn] of Object.entries(options.computed)) Object.defineProperty(vm, key, { get: fn.bind(vm) })
  return { vm, texts, ran, opened }
}

test('插件：清单不带名字，按名字和按遮过的路径都读不到，脱敏后的那份照常', async () => {
  const { vm, texts, opened } = pane()
  const list = await vm.handleCall('files.list', {})
  assert.ok(!JSON.stringify(list).includes(PARTY))
  assert.deepEqual(list.result.files.map(f => f.id), ['8', '9'])
  assert.equal((await vm.handleCall('files.read', { path: `合同/${PARTY}.docx` })).ok, false)
  const kept = await vm.handleCall('files.read', { path: list.result.files[0].path })
  assert.deepEqual([kept.ok, kept.error.message], [false, REFUSED])
  assert.deepEqual(texts, [])
  assert.equal((await vm.handleCall('files.read', { path: '合同/合同_脱敏.docx' })).ok, true)
  assert.deepEqual(texts, [9])
  await vm.handleCall('ui.openFile', { fileId: 8 })
  assert.equal(opened.at(-1)[1].fileId, 8, '律师在面板里点开它，照常打开')
  assert.ok(JSON.stringify(await vm.listProjectFiles()).includes(PARTY), '宿主自己的面板服务（例如脱敏）照旧认得它')
})

test('插件：编辑器命令对不给 AI 看的文件不执行', async () => {
  const kept = pane({ fileId: 8, aiBlocked: true })
  const answer = await kept.vm.handleCall('doc.exec', { action: 'get_document_text' })
  assert.deepEqual([answer.ok, answer.error.message, kept.ran], [false, REFUSED, []])
  const open = pane({ fileId: 9 })
  assert.equal((await open.vm.handleCall('doc.exec', { action: 'get_document_text' })).ok, true)
})

test('插件看到的证据链接：不带来自它的引文、章节和位置', () => {
  const link = { linkKey: 'k', docFileId: 8, anchorText: PARTY, sectionPath: PARTY, targets: [{ id: 1, fileId: 8, locator: { quote: PARTY } }, { id: 2, fileId: 9, locator: { quote: '甲方' } }] }
  const paths = new Map([[8, '遮过的名字'], [9, '合同_脱敏.docx']])
  const shown = toPluginLink(link, paths, new Set(['8']))
  assert.ok(!JSON.stringify(shown).includes(PARTY))
  assert.deepEqual(shown.targets[1].locator, { quote: '甲方' })
  assert.equal(toPluginLink(link, paths).anchorText, PARTY)
})

test('编辑器命令被拦时：知道脱敏后的那份，就在提示里带上', async () => {
  const kept = agent(8, [{ id: 8, name: PARTY + '.docx', aiBlocked: true }])
  kept.vm.$refs.fileTree = { allFiles: [{ id: 8, aiBlocked: true, aiRedactedFileId: 9 }, { id: 9, name: '合同_脱敏.docx' }] }
  await kept.vm.handleEditorCommand({ tool: 'editor_command', action: 'get_document_text', params: {}, conversationId: 'c', requestId: 'r', editorRunId: 'run' })
  assert.deepEqual(kept.notices, [[{ kind: 'ai_blocked', detail: '9/合同_脱敏.docx' }, 'c']])
})

test('20 个语种都有这几句，对话里的提示走自己的那一句', () => {
  assert.match(read('components/ChatInterface.vue'), /case 'ai_blocked': return t\(aiBlockedFeatureOn\(\) \? 'fileTree\.aiAccessChatNotice' : 'fileTree\.aiAccessChatNoticeOff', \{ name \}\)/)
  const locales = readdirSync(new URL('../../src/locales/', import.meta.url)).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    assert.match(read(`locales/${locale}/fileTree.js`), /aiAccessRefusal"?: "/, locale)
    assert.match(read(`locales/${locale}/fileTree.js`), /aiAccessChatNotice"?: ".*\{name\}/, locale)
    assert.match(read(`locales/${locale}/fileTree.js`), /aiAccessHiddenName"?: ".*\{id\}/, locale)
  }
})
