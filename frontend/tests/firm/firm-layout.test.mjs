// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolveInitialViewMode, resolveLayoutDefault } from '../../src/pages/project-overview/chatMode.js'

const source = readFileSync(new URL('../../src/pages/project-overview/firmLayout.js', import.meta.url), 'utf8')
const { firmLayoutData, firmLayoutComputed, firmLayoutMethods, FIRM_SIDE_PANES_MAX } = await import('data:text/javascript,' + encodeURIComponent(source
  .replace("'./chatMode.js'", `'${new URL('../../src/pages/project-overview/chatMode.js', import.meta.url)}'`)
  .replace("import { sourceChannelLabel } from '@/utils/conversationSource.js'", 'const sourceChannelLabel = value => value')
  .replace("import { getAiConversations } from '@/services/api.js'", 'const getAiConversations = id => globalThis.firmChats(id)')))

/** 只有这一份的页面：data、方法照搬，computed 现算 */
function pageOf(extra = {}) {
  const page = { isFirmMode: true, firmAssistantShown: false, unreadConversations: [], chatHistoryList: [], $refs: {}, $t: key => key,
    $nextTick: fn => fn(), triggerWorkbenchResize() {}, leaveFirmAssistant() {}, fetchChatHistory() {}, ...firmLayoutData(), ...firmLayoutMethods }
  for (const [key, get] of Object.entries(firmLayoutComputed)) Object.defineProperty(page, key, { get, configurable: true })
  return Object.defineProperties(page, Object.getOwnPropertyDescriptors(extra))
}
function withStorage(store, run) {
  const before = globalThis.uni
  globalThis.uni = { getStorageSync: key => store[key] || '', setStorageSync: (key, value) => { store[key] = value } }
  try { return run() } finally { globalThis.uni = before }
}

test('新用户默认事务所，用过的人不动，判过的不再改', () => {
  assert.deepEqual(resolveLayoutDefault({}), { value: 'firm', fresh: true })
  assert.deepEqual(resolveLayoutDefault({ used: true }), { value: 'ide', fresh: true })
  assert.deepEqual(resolveLayoutDefault({ stored: 'firm', used: true }), { value: 'firm', fresh: false })
  assert.deepEqual(resolveLayoutDefault({ stored: 'ide' }), { value: 'ide', fresh: false })
})

test('重开时：默认事务所的人照上次的布局，老用户仍是工作台', () => {
  assert.equal(resolveInitialViewMode({ layoutDefault: 'firm' }), 'firm')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'firm', lastViewMode: 'ide' }), 'ide')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'ide', lastViewMode: 'chat' }), 'ide')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'ide', lastViewMode: 'firm' }), 'firm')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'firm', startupEntryMode: 'chat' }), 'chat')
})

test('新用户第一次开就记下来，开过项目之后也还是事务所', () => {
  const store = {}
  withStorage(store, () => {
    const page = pageOf()
    assert.equal(page.layoutDefault(), 'firm')
    store.checkba_last_project_id = '7'
    assert.equal(page.layoutDefault(), 'firm')
  })
})

test('老用户只提示一次；新用户、客户、已经在用的人不提示', () => {
  const store = { checkba_last_project_id: '7' }
  withStorage(store, () => {
    const seen = extra => { const page = pageOf({ isFirmMode: false, ...extra }); page.nudgeFirmLayout(); return page.firmNudge }
    assert.equal(seen({ isClientView: true }), false)
    assert.equal(seen({ isFirmMode: true }), false)
    assert.equal(seen(), true)
    assert.equal(seen(), false)
  })
  withStorage({}, () => { const page = pageOf({ isFirmMode: false }); page.nudgeFirmLayout(); assert.equal(page.firmNudge, false) })
})

test('并排的对话：最多三条，同一条不开两份', () => {
  const page = pageOf({ currentConversationId: 'main' })
  const beside = id => page.openFirmBeside({ conversationId: id })
  beside('main'); assert.equal(page.firmPanes.length, 0, '正在看的那条不再开一份')
  beside('a'); beside('a'); assert.deepEqual(page.firmBesideIds, ['a'])
  page.addFirmPane(); page.addFirmPane(); beside('b')
  assert.equal(page.firmPanes.length, FIRM_SIDE_PANES_MAX)
  assert.equal(page.firmCanSplit, false)
  assert.equal(new Set(page.firmPanes.map(pane => pane.key)).size, FIRM_SIDE_PANES_MAX)
})

test('来自某条对话的动作送回开着它的那一格，没有就给主对话', () => {
  const main = { name: 'main' }, side = { name: 'side' }
  const page = pageOf({ $refs: { chatInterface: main } })
  page.addFirmPane('a'); page.setFirmPane(page.firmPanes[0].key, { chat: () => side })
  assert.equal(page.chatPaneFor('a'), side)
  assert.equal(page.chatPaneFor('b'), main)
  assert.deepEqual(page.openChats(), [main, side])
})

test('有没发的话时先问再关', () => {
  let asked = null
  const before = globalThis.uni
  globalThis.uni = { showModal: options => { asked = options } }
  try {
    const page = pageOf()
    let text = '写了一半'
    page.addFirmPane('a'); page.setFirmPane(page.firmPanes[0].key, { chat: () => ({ unsentText: () => text }) })
    page.closeFirmPane(page.firmPanes[0]); assert.equal(page.firmPanes.length, 1)
    asked.success({ confirm: false }); assert.equal(page.firmPanes.length, 1)
    asked.success({ confirm: true }); assert.equal(page.firmPanes.length, 0)
    page.addFirmPane('b'); text = ''; page.closeFirmPane(page.firmPanes[0]); assert.equal(page.firmPanes.length, 0)
  } finally { globalThis.uni = before }
})

test('并排打开一条已有对话：里面刚建好时报的「没有对话」不会把它冲掉', () => {
  const sfc = readFileSync(new URL('../../src/components/firm/FirmChatPane.vue', import.meta.url), 'utf8')
  const script = sfc.match(/<script>([\s\S]*)<\/script>/)[1].replace(/^import .*$/gm, '').replace('export default', 'return')
  const pane = new Function('ChatInterface', 'AwdLoadingBlock', 'getAiHistory', 'errorText', script)()
  const opened = id => { const sent = [], vm = { conversationId: id, $emit: (name, value) => sent.push([name, value]) }; Object.assign(vm, pane.data.call(vm)); return { vm, sent } }
  const old = opened('c1'); pane.methods.changed.call(old.vm, null)
  assert.deepEqual(old.sent, [])
  const fresh = opened(null); assert.equal(fresh.vm.restoring, false)
  pane.methods.changed.call(fresh.vm, 'c2')
  assert.deepEqual(fresh.sent, [['conversation', 'c2']])
})

test('软件替用户发话前，正看着助理的先回到案件对话；工作台里不动助理标签', async () => {
  const host = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const method = (name) => {
    const start = host.indexOf(`\n    ${name}() {`) + 1
    assert.ok(start > 0, name)
    return host.slice(start, host.indexOf('\n    },', start) + 6)
  }
  const methods = new Function(`return { ${method('async resolveChatInterface')}, ${method('leaveFirmAssistant')} }`)()
  const chat = { sendExternalPrompt() {} }
  const page = (isFirmMode) => ({ isFirmMode, hasProject: true, showAiPanel: true, rightPaneKey: 'ai', chatCanvasOpen: true, $refs: { chatInterface: chat }, $nextTick: async () => {}, ...methods,
    leftFiles: [{ id: 'a', tabType: 'assistant' }], rightFiles: [], activeFileIdLeft: 'a', activeFileIdRight: null,
    get assistantVisible() { return this.activeFileIdLeft === 'a' }, chatHasCanvasTabs: false })
  const firm = page(true)
  assert.equal(await firm.resolveChatInterface(), chat)
  assert.equal(firm.assistantVisible, false)
  assert.equal(firm.chatCanvasOpen, false)
  const ide = page(false)
  assert.equal(await ide.resolveChatInterface(), chat)
  assert.equal(ide.assistantVisible, true)
})

test('左栏改名、置顶、删除走工作台原有的那一套，做完按后端的重取那个案件', async () => {
  const did = []
  const chat = { conversationId: 'c1', title: '旧' }
  const page = pageOf({
    saveConversationTitle: async (item, title) => { did.push(['rename', item, title]) },
    togglePinConversation: async item => { did.push(['pin', item]) },
    confirmDeleteConversation: async item => { did.push(['delete', item]) },
    $refs: { firmSidebar: { reloadConversations: id => did.push(['reload', id]) } },
  })
  await page.onFirmChatAction({ action: 'rename', projectId: 7, chat, title: '新' })
  await page.onFirmChatAction({ action: 'pin', projectId: 7, chat })
  await page.onFirmChatAction({ action: 'delete', projectId: 8, chat })
  assert.deepEqual(did, [['rename', chat, '新'], ['reload', 7], ['pin', chat], ['reload', 7], ['delete', chat], ['reload', 8]])
})

const sidebar = () => {
  const sfc = readFileSync(new URL('../../src/components/firm/FirmSidebar.vue', import.meta.url), 'utf8')
  const script = sfc.match(/<script>([\s\S]*)<\/script>/)[1].replace(/^import [\s\S]*? from .*$/gm, '').replace('export default', 'return')
  const names = ['h', 'ICONS', 'FIRST_CONVERSATIONS', 'AwdFold', 'AiAccountSwitch', 'AwdLoadingBlock', 'AwdInlineError', 'AssistantAvatar', 'AssistantCreateDialog', 'TabContextMenu', 'matterAvatar', 'getAiConversations', 'getRecentAiConversations', 'mergeRecent']
  return deps => new Function(...names, script)(...names.map(name => deps[name]))
}

test('左栏改名：没改、清空、按 Esc 都不提交，输入法选字的回车不算，回车后失焦只提交一次', () => {
  const { data, methods } = sidebar()({})
  const before = globalThis.document
  globalThis.document = { activeElement: null }
  try {
    const sent = [], chat = { conversationId: 'c1', title: '旧' }
    const vm = { ...data(), byMatter: { 7: { total: 1, list: [chat] } }, $refs: {}, $nextTick() {}, $emit: (name, value) => sent.push(value), ...methods }
    const start = title => { vm._menuChat = { projectId: 7, chat }; vm.onChatMenu('rename'); vm.renaming.title = title }
    start('旧'); vm.finishRename(true)
    start('  '); vm.finishRename(true)
    start('新'); vm.finishRename(false)
    assert.deepEqual(sent, [])
    start('新'); vm.onRenameEnter({ isComposing: true }); assert.ok(vm.renaming)
    vm.onRenameEnter({ preventDefault() {} }); vm.finishRename(true)
    assert.deepEqual(sent, [{ action: 'rename', projectId: 7, chat, title: '新' }])
    assert.equal(vm.byMatter[7].list[0].title, '新')
  } finally { globalThis.document = before }
})

test('删掉之后，删之前发出去的清单请求晚到也不会把那条带回来', async () => {
  const waiting = []
  const later = () => new Promise(resolve => waiting.push(resolve))
  const { data, methods } = sidebar()({ getAiConversations: later, getRecentAiConversations: later, mergeRecent: (_, recent) => recent })
  const vm = { ...data(), projectId: 1, matters: [{ id: 7 }], ...methods }
  const old = [vm.loadConversations(7), vm.loadRecent()], now = vm.reloadConversations(7)
  waiting[2]([{ conversationId: 'b' }]); await now
  waiting[0]([{ conversationId: 'a' }, { conversationId: 'b' }]); waiting[1]({ 7: { total: 2, list: [] } }); await Promise.all(old)
  assert.deepEqual(vm.byMatter, { 7: { total: 1, list: [{ conversationId: 'b' }] } })
})

test('看过的案件换走后照旧展开；自己收起过的不再展开', () => {
  const { data, methods, computed } = sidebar()({})
  const vm = { ...data(), ...methods, projectId: 1 }
  vm.visit(); vm.projectId = 2; vm.visit()
  const opened = computed.matterRows.toString()
  assert.deepEqual(vm.visited, { 1: true, 2: true })
  assert.match(opened, /isMatterOpen\(project\.id, \{ \.\.\.this\.visited, \.\.\.this\.choices \}, this\.projectId\)/)
})

// ---- 另一个案件的对话并排开着 ----
const overview = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const cut = (text, head, indent = '    ') => {
  const start = text.indexOf(`\n${indent}${head}`) + 1
  assert.ok(start > 0, head)
  return text.slice(start, text.indexOf(`\n${indent}},`, start) + indent.length + 3)
}
const other = { conversationId: 'x', projectId: 9, projectName: '南桥', title: '给出租人的回函', sourceChannel: null }

test('别的案件的对话并排开着：标题、只读看它自己的，不算进能动这里文件的对话', async () => {
  const main = { name: 'main' }, side = { name: 'side' }, reloaded = []
  const page = pageOf({ projectId: 3, $refs: { chatInterface: main, firmSidebar: { reloadConversations: id => reloaded.push(id) } } })
  page.openFirmBeside(other)
  const pane = page.firmPanes[0]
  page.setFirmPane(pane.key, { chat: () => side })
  assert.equal(page.firmPaneTitle(pane), '给出租人的回函')
  assert.deepEqual(page.openChats(), [main])
  assert.equal(page.chatPaneFor('x'), side)
  globalThis.firmChats = async id => { assert.equal(id, '9'); return [{ conversationId: 'x', title: '改过的标题', sourceChannel: 'wechat' }] }
  await page.refreshFirmPane(pane)
  assert.equal(page.firmPaneTitle(pane), '改过的标题')
  assert.equal(page.firmPaneReadOnly(pane), 'wechat')
  assert.deepEqual(reloaded, ['9'])
  page.splitFirmPane(pane)
  assert.deepEqual({ ...page.firmPanes[1], key: 0 }, { key: 0, conversationId: null, matter: { id: '9', name: '南桥', title: '', sourceChannel: null }, draft: null })
  page.firmPanes.pop()
  page.openFirmBeside({ ...other, conversationId: 'same', projectId: '3' })
  assert.equal(page.firmPanes[1].matter, null, '同一个案件的不算别的案件')
})

test('取标题的这会儿换了一条：晚到的不盖上去', async () => {
  const page = pageOf({ projectId: 3 })
  page.openFirmBeside(other)
  let answer
  globalThis.firmChats = () => new Promise(resolve => { answer = resolve })
  const pending = page.refreshFirmPane(page.firmPanes[0])
  page.firmPanes[0].conversationId = 'y'
  answer([{ conversationId: 'x', title: '旧的' }]); await pending
  assert.equal(page.firmPaneTitle(page.firmPanes[0]), '给出租人的回函')
})

test('左栏点一条已经并排开着的：不管哪个案件都只聚焦，不整页换', () => {
  const { openFirmConversation } = new Function(`return { ${cut(overview, 'openFirmConversation({')} }`)()
  const did = []
  const page = pageOf({ projectId: 3, openFirmConversation, focusFirmChat: id => did.push(id), leaveWorkbench: url => did.push(url) })
  page.openFirmBeside(other); did.length = 0
  page.openFirmConversation({ projectId: 9, conversationId: 'x' })
  assert.deepEqual(did, ['x'])
  page.openFirmConversation({ projectId: 9, conversationId: 'z' })
  assert.match(did[1], /id=9&mode=firm&conversationId=z$/)
})

test('别的案件的对话：编辑器指令一律当场回绝，一条也不往下传；同案的照旧', () => {
  const actions = readFileSync(new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
  const sent = [], passed = [], events = [], said = []
  const { handleFirmPaneAction, _notExecuted } = new Function('sendEditorResult', 'uni', `return { ${cut(actions, 'handleFirmPaneAction(')} ${cut(actions, '_notExecuted(')} }`)(
    (...args) => { sent.push(args); return Promise.resolve() }, { $emit: (...args) => events.push(args) })
  const page = { $t: key => key, handleFirmPaneAction, _notExecuted, handleClientAction: action => passed.push(action) }
  const away = { matter: { id: '9', name: '南桥' } }
  const edit = { tool: 'editor_command', action: 'doc_replace', conversationId: 'x', requestId: 'r1' }
  page.handleFirmPaneAction(away, edit)
  page.handleFirmPaneAction(away, { action: 'doc_stream_end', payload: { receiptId: 'r2', conversationId: 'x' }, report: text => said.push(text) })
  for (const action of ['doc_open_file', 'doc_reload_file', 'text_reload_file', 'doc_stream_data', 'plugin_open_locator']) page.handleFirmPaneAction(away, { action, fileId: 1 })
  page.handleFirmPaneAction(away, { action: 'refresh_files' })
  page.handleFirmPaneAction(away, undefined)
  assert.deepEqual(passed, [])
  assert.deepEqual(sent.map(args => args.slice(0, 3)), [['x', 'r1', false], ['x', 'r2', false]])
  assert.equal(sent[0][3].code, 'EDITOR_NOT_EXECUTED'); assert.equal(sent[0][3].retryable, false)
  assert.equal(said.length, 1)
  assert.deepEqual(events, [['awd:files-changed', { projectId: 9 }]])
  page.handleFirmPaneAction({ matter: null }, edit); assert.deepEqual(passed, [edit])
})

test('别的案件的对话：不能插入到开着的文件，导出进它自己的案件，打开文件要换过去', async () => {
  const did = []
  const page = pageOf({ projectId: 3, handleChatInterfaceAction: action => did.push(action.type), openExportDialog: (msg, id, matter) => did.push(matter.id), leaveWorkbench: url => did.push(url) })
  page.openFirmBeside(other)
  const pane = page.firmPanes[0]
  page.onFirmPaneMessage(pane, { type: 'insert' }); page.onFirmPaneMessage(pane, { type: 'replace' }); assert.deepEqual(did, [])
  page.onFirmPaneMessage(pane, { type: 'export', msg: {}, conversationId: 'x' }); assert.deepEqual(did, ['9'])
  page.onFirmPaneMessage(pane, { type: 'save-vault' }); assert.equal(did[1], 'save-vault')
  const tabs = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
  const { openFirmPaneFile } = new Function('getProjectFiles', 'findChatFile', 'uni', `return { ${cut(tabs, 'async openFirmPaneFile(')} }`)(
    async id => { assert.equal(id, '9'); return [{ id: 71, name: '回函.docx' }] }, (files, { name }) => files.find(file => file.name === name), {})
  await openFirmPaneFile.call(Object.assign(page, { handleOpenFileFromChat: () => assert.fail('不能在这个案件里按名字找') }), pane, { name: '回函.docx' })
  assert.match(did[2], /id=9&mode=firm&conversationId=x&openFileId=71$/)
})

test('这个案件的文件拖不进别的案件的对话，电脑里的文件照收', () => {
  const run = ({ external = false, tab = null, stale = null }) => {
    const did = [], document = { __checkbaDraggedFile: stale }
    const { dropOnOtherMatter } = new Function('nativeDataTransfer', 'captureDroppedFiles', 'isExternalFileDrag', 'host', 'uni', 'document', `return { ${cut(overview, 'dropOnOtherMatter(e')} }`)(
      () => ({}), () => ['电脑里的'], () => external, {}, { showToast: ({ title }) => did.push(title) }, document)
    const page = pageOf({ projectId: 3, draggingTab: tab, onTabDragEnd() {}, finishInternalFileDragOnAiDrop() {}, dropOnOtherMatter, handleAiDrop: () => assert.fail('不走这个案件的收法') })
    page.openFirmBeside(other)
    page.setFirmPane(page.firmPanes[0].key, { chat: () => ({ uploadLocalFilesAndAddContext: files => did.push(...files) }) })
    page.onFirmPaneDrop(page.firmPanes[0], {})
    assert.equal(document.__checkbaDraggedFile, null)
    return did
  }
  const refused = ['workbench.firm.dropOtherMatter']
  assert.deepEqual(run({}), refused)
  assert.deepEqual(run({ external: true, tab: { fileId: 5 } }), refused)
  assert.deepEqual(run({ external: true, stale: { id: 5 } }), refused)
  assert.deepEqual(run({ external: true }), ['电脑里的'])
})
