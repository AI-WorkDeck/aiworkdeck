// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { firmKeyOf, keyHint, typingKeeps } from '../../src/pages/project-overview/firmKeys.js'
import { resolveInitialViewMode, resolveLayoutDefault } from '../../src/pages/project-overview/chatMode.js'

const source = readFileSync(new URL('../../src/pages/project-overview/firmLayout.js', import.meta.url), 'utf8')
const { firmLayoutData, firmLayoutComputed, firmLayoutMethods, FIRM_SIDE_PANES_MAX } = await import('data:text/javascript,' + encodeURIComponent(source
  .replace("'./chatMode.js'", `'${new URL('../../src/pages/project-overview/chatMode.js', import.meta.url)}'`)
  .replace("'./firmTrail.js'", `'${new URL('../../src/pages/project-overview/firmTrail.js', import.meta.url)}'`)
  .replace("'./firmTabDrag.js'", `'${new URL('../../src/pages/project-overview/firmTabDrag.js', import.meta.url)}'`)
  .replace("'../../config/icons.js'", `'${new URL('../../src/config/icons.js', import.meta.url)}'`)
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

test('重开时：升级保留原布局，明确指定的启动页优先', () => {
  assert.equal(resolveInitialViewMode({ layoutDefault: 'firm' }), 'firm')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'firm', lastViewMode: 'ide' }), 'ide')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'ide', lastViewMode: 'chat' }), 'chat')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'ide', startupEntryMode: 'welcome', lastViewMode: 'chat' }), 'ide')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'ide', lastViewMode: 'ide' }), 'ide')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'ide', lastViewMode: 'firm' }), 'firm')
  assert.equal(resolveInitialViewMode({ layoutDefault: 'firm', startupEntryMode: 'chat' }), 'chat')
})

test('升级只留下启动偏好时也算用过，只提示一次', () => {
  withStorage({ awd_startup_entry_mode: 'chat' }, () => {
    const old = pageOf({ isFirmMode: false })
    assert.equal(old.layoutDefault(), 'ide')
    old.nudgeFirmLayout()
    assert.equal(old.firmNudge, true)
    const next = pageOf({ isFirmMode: false })
    next.nudgeFirmLayout()
    assert.equal(next.firmNudge, false)
  })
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

test('本机记录没了、自己的案件还在，仍是用过的人：回工作台，提示一次', async () => {
  const store = {}
  const before = globalThis.uni
  globalThis.uni = { getStorageSync: key => store[key] || '', setStorageSync: (key, value) => { store[key] = value } }
  try {
    const page = pageOf({ isFirmMode: false })
    assert.equal(page.layoutDefault(), 'firm')
    assert.equal(page._layoutUnconfirmed, true)
    assert.equal(await page.confirmNewUser(async () => [{ id: 7, myRole: 'OWNER' }]), true)
    assert.equal(page.layoutDefault(), 'ide')
    page.nudgeFirmLayout()
    assert.equal(page.firmNudge, true)
  } finally { globalThis.uni = before }
})

test('没有案件、只是被请进别人的案件、清单没读到：都还是新用户；核过一次不再核', async () => {
  const lists = [async () => [], async () => [{ id: 7, myRole: 'MEMBER' }], async () => { throw new Error('读不到') }]
  for (const load of lists) {
    const store = {}
    const before = globalThis.uni
    globalThis.uni = { getStorageSync: key => store[key] || '', setStorageSync: (key, value) => { store[key] = value } }
    try {
      const page = pageOf({ isFirmMode: false })
      page.layoutDefault()
      assert.equal(await page.confirmNewUser(load), false)
      assert.equal(page.layoutDefault(), 'firm')
      assert.equal(page._layoutUnconfirmed, false)
      const again = pageOf({ isFirmMode: false })
      again.layoutDefault()
      assert.equal(again._layoutUnconfirmed, undefined)
    } finally { globalThis.uni = before }
  }
})

test('换账号：布局和提示都跟着这台电脑，不重新判、不再提示', () => {
  const store = { checkba_last_project_id: '7' }
  withStorage(store, () => {
    const page = pageOf({ isFirmMode: false })
    page.nudgeFirmLayout()
    delete store.checkba_last_project_id // 切换本机身份时会删掉它
    const next = pageOf({ isFirmMode: false })
    next.nudgeFirmLayout()
    assert.equal(next.layoutDefault(), 'ide')
    assert.equal(next._layoutUnconfirmed, undefined)
    assert.equal(next.firmNudge, false)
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
  beside('a'); beside('a'); assert.deepEqual([page.firmFrontId, page.firmBesideIds], ['a', ['main']], '新开的那格就是当前格')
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

test('收起一格时里面还在改文件：改动交回页面，按那个案件做；页面拆掉时停', () => {
  const page = pageOf(), done = []
  let handler, stopped = 0
  page.handleFirmPaneAction = (pane, action) => done.push([pane.matter?.id, action])
  page.addFirmPane('a', { id: '8', name: '乙案' }); page.setFirmPane(page.firmPanes[0].key, { chat: () => ({ handOff: fn => { handler = fn; return () => { stopped++ } } }) })
  page.dropFirmPane(page.firmPanes[0])
  handler('改第三处')
  assert.deepEqual(done, [['8', '改第三处']])
  page.addFirmPane('b'); page.setFirmPane(page.firmPanes[0].key, { chat: () => ({ handOff: () => null }) })
  page.dropFirmPane(page.firmPanes[0])
  page.stopFirmLeftRuns(); page.stopFirmLeftRuns()
  assert.equal(stopped, 1)
})

test('有没发的话时先问再关', async () => {
  let asked = null
  const before = globalThis.uni
  globalThis.uni = { showModal: options => { asked = options } }
  try {
    const page = pageOf()
    let text = '写了一半'
    page.addFirmPane('a'); page.setFirmPane(page.firmPanes[0].key, { chat: () => ({ unsentText: () => text }) })
    let closing = page.closeFirmPane(page.firmPanes[0]); assert.equal(page.firmPanes.length, 1)
    asked.success({ confirm: false }); await closing; assert.equal(page.firmPanes.length, 1)
    closing = page.closeFirmPane(page.firmPanes[0])
    asked.success({ confirm: true }); await closing; assert.equal(page.firmPanes.length, 0)
    page.addFirmPane('b'); text = ''; page.closeFirmPane(page.firmPanes[0]); assert.equal(page.firmPanes.length, 0)
  } finally { globalThis.uni = before }
})

test('并排打开一条已有对话：里面刚建好时报的「没有对话」不会把它冲掉', () => {
  const sfc = readFileSync(new URL('../../src/components/firm/FirmChatPane.vue', import.meta.url), 'utf8')
  const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.lastIndexOf('</script>')).replace(/^import .*$/gm, '').replace('export default', 'return')
  const pane = new Function('ChatInterface', 'FirmChatTabs', 'AwdLoadingBlock', 'getAiHistory', 'errorText', script)()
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
  const script = sfc.slice(sfc.indexOf('<script>') + 8, sfc.lastIndexOf('</script>')).replace(/^import [\s\S]*? from .*$/gm, '').replace('export default', 'return')
  const names = ['h', 'ICONS', 'FIRST_CONVERSATIONS', 'AwdFold', 'AiAccountSwitch', 'AwdLoadingBlock', 'AwdInlineError', 'AssistantAvatar', 'AssistantCreateDialog', 'TabContextMenu', 'matterAvatar', 'getAiConversations', 'getRecentAiConversations', 'mergeRecent', 'SHUT_SECTIONS_KEY', 'getCurrentUser']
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

test('助理第二行：先说等你决定和出错，再说正在做的那一步，然后才是最后说的一句', () => {
  const { methods } = sidebar()({})
  const line = item => methods.assistantLine.call({ stateLabel: state => state, $t: (key, args) => `${key.split('.').pop()}:${Object.values(args)}` },
    { talks: [], matterCount: 2, runningCount: 0, state: '', ...item })
  const doing = { state: 'running', title: '核对合同', runStep: '修改正文 · 合同.docx' }
  assert.equal(line({ state: 'waiting', talks: [doing] }), 'waiting')
  assert.equal(line({ state: 'error', talks: [doing] }), 'error')
  assert.equal(line({ state: 'running', talks: [doing], runningCount: 1 }), '修改正文 · 合同.docx')
  assert.equal(line({ state: 'running', talks: [{ ...doing, runStep: null }], runningCount: 1 }), 'assistantDoing:核对合同')
  assert.equal(line({ state: 'running', runningCount: 3 }), 'assistantRunning:3')
  assert.equal(line({}), 'assistantMatters:2')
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
  assert.deepEqual({ ...page.firmPanes[1], key: 0 }, { key: 0, conversationId: null, matter: { id: '9', name: '南桥', title: '', sourceChannel: null }, tabs: [], draft: null })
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
  page.firmFrontKey = null
  page.openFirmConversation({ projectId: 9, conversationId: 'z' })
  assert.match(did[1], /id=9&mode=firm&conversationId=z$/)
})

test('左栏点的对话开在当前格；当前格是别的案件的就进中间那条', () => {
  const { openFirmConversation } = new Function(`return { ${cut(overview, 'openFirmConversation({')} }`)()
  const did = []
  const page = pageOf({ projectId: 3, currentConversationId: 'main', openFirmConversation, loadHistoryChat: chat => did.push(chat.conversationId), leaveWorkbench: () => did.push('换页') })
  page.addFirmPane('a')
  const [same] = page.firmPanes
  page.openFirmConversation({ projectId: 3, conversationId: 'b' })
  assert.deepEqual([did, same.conversationId, same.tabs], [[], 'b', ['a', 'b']])
  page.openFirmConversation({ projectId: 3, conversationId: 'main' })
  assert.deepEqual([did, same.conversationId, page.firmFrontId], [[], 'b', 'main'], '已经开在中间的：只是换成看它')
  page.openFirmConversation({ projectId: 3, conversationId: 'c' })
  assert.deepEqual(did, ['c'])
  page.openFirmBeside(other)
  page.openFirmConversation({ projectId: 9, conversationId: 'z' })
  assert.deepEqual([did, page.firmPanes[1].conversationId], [['c'], 'z'], '和当前格同一个案件：不整页换')
  page.openFirmConversation({ projectId: 3, conversationId: 'd' })
  assert.deepEqual([did, page.firmFrontKey], [['c', 'd'], null])
  page.firmFrontKey = same.key
  page.dropFirmPane(same)
  assert.equal(page.firmFrontPane, null, '当前格收起了，回到中间那条')
})

test('别的案件的对话：编辑器指令交给它自己案件那一边，版本操作当场回绝；同案的照旧', async () => {
  const actions = readFileSync(new URL('../../src/pages/project-overview/agentClientActions.js', import.meta.url), 'utf8')
  const sent = [], passed = [], events = [], theirs = []
  const { handleFirmPaneAction, _notExecuted } = new Function('sendEditorResult', 'uni', `return { ${cut(actions, 'handleFirmPaneAction(')} ${cut(actions, '_notExecuted(')} }`)(
    (...args) => { sent.push(args); return Promise.resolve() }, { $emit: (...args) => events.push(args) })
  let read
  const page = { $t: key => key, handleFirmPaneAction, _notExecuted, handleClientAction: action => passed.push(action),
    ensureMatterAccess: id => { assert.equal(id, '9'); return read }, matterScope: matter => ({ handleClientAction: action => theirs.push([matter.id, action.action]) }) }
  const away = { matter: { id: '9', name: '南桥' } }
  const edit = { tool: 'editor_command', action: 'doc_replace', conversationId: 'x', requestId: 'r1' }
  let known
  read = new Promise(resolve => { known = resolve })
  const first = page.handleFirmPaneAction(away, { action: 'doc_open_file' }), second = page.handleFirmPaneAction(away, edit)
  assert.deepEqual(theirs, [], '能不能改还没读到，先不动')
  known(); await first; await second
  assert.deepEqual(theirs, [['9', 'doc_open_file'], ['9', 'doc_replace']], '读到以后按原来的先后')
  read = null
  page.handleFirmPaneAction(away, { action: 'doc_stream_end' }); assert.equal(theirs.length, 3)
  page.handleFirmPaneAction(away, { ...edit, action: 'project_version_action' })
  page.handleFirmPaneAction(away, { action: 'refresh_files' })
  page.handleFirmPaneAction(away, undefined)
  assert.equal(theirs.length, 3)
  assert.deepEqual(passed, [], '一条也不进打开着的案件')
  assert.deepEqual(sent.map(args => args.slice(0, 3)), [['x', 'r1', false]])
  assert.equal(sent[0][3].code, 'EDITOR_NOT_EXECUTED'); assert.equal(sent[0][3].retryable, false)
  assert.deepEqual(events, [['awd:files-changed', { projectId: 9 }]])
  page.handleFirmPaneAction({ matter: null }, edit); assert.deepEqual(passed, [edit])
})

test('别的案件的对话：插入、替换、打开文件、导出都进它自己的案件', async () => {
  const did = []
  const scope = { id: '9' }
  const page = pageOf({ projectId: 3, handleChatInterfaceAction: action => did.push(action.type), openExportDialog: (msg, id, matter) => did.push(matter.id),
    matterScope: matter => { assert.equal(matter.id, '9'); return scope },
    $options: { methods: { insertAiMessageToDoc(msg) { did.push(['insert', this === scope, msg]) }, applyAiMessageToSelection(msg) { did.push(['replace', this === scope, msg]) } } },
    openMatterFile: (matter, target) => did.push([matter.id, target.name]) })
  page.openFirmBeside(other)
  const pane = page.firmPanes[0]
  page.onFirmPaneMessage(pane, { type: 'insert', msg: 1 }); page.onFirmPaneMessage(pane, { type: 'replace', msg: 2 })
  page.onFirmPaneMessage(pane, { type: 'export', msg: {}, conversationId: 'x' })
  page.onFirmPaneMessage(pane, { type: 'save-vault' })
  const tabs = readFileSync(new URL('../../src/pages/project-overview/fileOpenTabs.js', import.meta.url), 'utf8')
  const { openFirmPaneFile } = new Function(`return { ${cut(tabs, 'async openFirmPaneFile(')} }`)()
  await openFirmPaneFile.call(Object.assign(page, { handleOpenFileFromChat: () => assert.fail('不能在这个案件里按名字找') }), pane, { name: '回函.docx' })
  assert.deepEqual(did, [['insert', true, 1], ['replace', true, 2], '9', 'save-vault', ['9', '回函.docx']])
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

test('并排的每一格有自己的标签：＋加在这一格，关当前的换到旁边，关最后一条收起这一格', () => {
  const page = pageOf({ chatHistoryList: ['a', 'b', 'c'].map(id => ({ conversationId: id, title: `对话${id}` })) })
  page.openFirmBeside({ conversationId: 'a', projectId: null, title: '对话a' })
  const pane = page.firmPanes[0]
  const ids = () => page.firmPaneTabs(pane).map(tab => tab.id + (tab.active ? '*' : ''))
  page.pickFirmPaneTab(pane, 'b')
  assert.deepEqual(ids(), ['a', 'b*'])
  page.showInFirmPane(pane, null)
  assert.deepEqual(ids(), ['a', 'b', '*'])
  page.pickFirmPaneTab(pane, 'a')
  assert.deepEqual(ids(), ['a*', 'b'])
  page.closeFirmPaneTab(pane, 'a')
  assert.deepEqual(ids(), ['b*'])
  assert.equal(page.firmPanes.length, 1)
  page.closeFirmPaneTab(pane, 'b')
  assert.equal(page.firmPanes.length, 0)
})

test('删掉的对话从那一格的标签里拿走，只有它一条的连格一起收', () => {
  const page = pageOf({ chatHistoryList: ['a', 'b'].map(id => ({ conversationId: id, title: id })) })
  page.openFirmBeside({ conversationId: 'a', projectId: null, title: 'a' })
  const pane = page.firmPanes[0]
  page.pickFirmPaneTab(pane, 'b')
  page.takeFromFirmPane(pane, 'b')
  assert.equal(pane.conversationId, 'a')
  assert.deepEqual(pane.tabs, ['a'])
  page.takeFromFirmPane(pane, 'a')
  assert.equal(page.firmPanes.length, 0)
})

test('别的案件那一格：开一条新的再点回去，标题和只读还是它自己的', async () => {
  const before = globalThis.firmChats
  globalThis.firmChats = async () => [{ conversationId: 'x', title: '给出租人的回函', sourceChannel: '客户助手' }, { conversationId: 'y', title: '比较续约稿' }]
  try {
    const page = pageOf()
    page.openFirmBeside({ conversationId: 'x', projectId: 9, projectName: '南桥', title: '给出租人的回函', sourceChannel: '客户助手' })
    const pane = page.firmPanes[0]
    await new Promise(done => setImmediate(done))
    page.showInFirmPane(pane, null)
    assert.equal(page.firmPaneTitle(pane), '')
    assert.equal(page.firmPaneReadOnly(pane), null)
    assert.equal(page.firmPaneTabs(pane)[0].title, '给出租人的回函')
    page.pickFirmPaneTab(pane, 'x')
    assert.equal(page.firmPaneTitle(pane), '给出租人的回函')
    assert.equal(page.firmPaneReadOnly(pane), '客户助手')
    page.pickFirmPaneTab(pane, 'y')
    assert.equal(page.firmPaneReadOnly(pane), null)
    assert.equal(pane.matter.name, '南桥')
  } finally { globalThis.firmChats = before }
})

test('左栏点一条在某一格标签里、眼下没开着的：换到那一格显示，不在中间再开一份', () => {
  const page = pageOf({ chatHistoryList: ['a', 'b'].map(id => ({ conversationId: id, title: id })) })
  page.openFirmBeside({ conversationId: 'a', projectId: null, title: 'a' })
  const pane = page.firmPanes[0]
  page.pickFirmPaneTab(pane, 'b')
  assert.equal(page.firmPaneWith('a'), pane)
  page.openFirmBeside({ conversationId: 'a', projectId: null, title: 'a' })
  assert.equal(pane.conversationId, 'a')
  assert.equal(page.firmPanes.length, 1)
})

test('事务所快捷键：Mac 用 ⌘、其余用 Ctrl；别的组合、选字途中都不算；俄文键盘按键位认', () => {
  const press = (key, extra = {}, mac = true) => firmKeyOf({ key, metaKey: mac, ctrlKey: !mac, ...extra }, mac)
  assert.deepEqual(['k', 'n', 'l'].map(key => press(key)), ['search', 'new', 'files'])
  assert.deepEqual(['k', 'n', 'l'].map(key => press(key, {}, false)), ['search', 'new', 'files'])
  assert.deepEqual(['ArrowUp', 'ArrowDown'].map(key => press(key, { shiftKey: true })), ['up', 'down'])
  assert.equal(press('л', { code: 'KeyK' }), 'search')
  // ⌘⇧N 是菜单里的「新建项目」，⌘↑ 归系统，Mac 上的 Ctrl+K 归输入框
  for (const [key, extra] of [['n', { shiftKey: true }], ['ArrowUp', {}], ['k', { metaKey: false, ctrlKey: true }], ['k', { altKey: true }], ['k', { isComposing: true }], ['j', {}]]) assert.equal(press(key, extra), '', key)
  assert.equal(keyHint('K', true) + keyHint('K', false), '⌘KCtrl+K')
})

test('快捷键让位：右侧文件里打字、弹窗开着都不接；写了字的框留着选到开头结尾，空框照样换', () => {
  const before = globalThis.document
  const dialogs = []
  globalThis.document = { querySelectorAll: () => dialogs }
  const field = (value, inFiles = false) => ({ value, closest(what) { return what.startsWith('input') ? this : inFiles ? {} : null } })
  try {
    assert.equal(typingKeeps('search', field('', true)), true)
    assert.equal(typingKeeps('search', field('', true), { assistant: true }), false)
    assert.equal(typingKeeps('search', field('写到一半')), false)
    assert.equal(typingKeeps('down', field('写到一半')), true)
    assert.equal(typingKeeps('down', field('')), false)
    assert.equal(typingKeeps('down', { closest: () => null }), false)
    dialogs.push({ getClientRects: () => [] }) // 留在页面里但没露着的不算
    assert.equal(typingKeeps('new', { closest: () => null }), false)
    dialogs.push({ getClientRects: () => [{}] })
    assert.equal(typingKeeps('new', { closest: () => null }), true)
  } finally { globalThis.document = before }
})

test('快捷键各做各的：搜索先把左栏放出来，新对话进当前那一格的案件，没有案件时不开右侧，按住不连跳', () => {
  const done = []
  const event = { preventDefault() {}, stopPropagation() {} }
  const page = pageOf({ hasProject: true, chatSidebarCollapsed: true, firmSidePane: 'market', $refs: { firmSidebar: { focusSearch: () => done.push('focus'), step: delta => done.push(delta) } },
    startFirmChat: id => done.push(['new', id]), toggleChatCanvas: () => done.push('files') })
  page.onFirmKey('search', event)
  assert.deepEqual([page.chatSidebarCollapsed, page.firmSidePane], [false, ''])
  page.onFirmKey('new', event)
  page.firmPanes = [{ key: 'p1', matter: { id: '9' } }]
  page.firmFrontKey = 'p1'
  page.onFirmKey('new', event)
  page.onFirmKey('files', event)
  page.hasProject = false
  page.onFirmKey('files', event)
  page.onFirmKey('down', event)
  page.onFirmKey('down', { ...event, repeat: true })
  page.onFirmKey('up', event)
  assert.deepEqual(done, ['focus', ['new', null], ['new', '9'], 'files', 1, -1])
})

test('左栏两段收放：记住收着哪段，两段高度一起走，收着的那段到最后才隐去，减少动效时直接切换', async () => {
  const { data, methods, computed } = sidebar()({ SHUT_SECTIONS_KEY: 'shut' })
  const before = { window: globalThis.window, uni: globalThis.uni }
  const moves = [], store = {}
  const box = (name, heights) => ({ name, get offsetHeight() { return heights.length > 1 ? heights.shift() : heights[0] }, querySelector: () => box(name + '-list', [0]),
    animate(frames, time) { const fold = { name, frames, time, cancel() { fold.cancelled = true } }; moves.push(fold); return fold } })
  let reduced = false
  globalThis.window = { matchMedia: () => ({ matches: reduced }) }
  globalThis.uni = { setStorageSync: (key, value) => { store[key] = value } }
  try {
    const vm = { ...data(), searching: false, ...methods, $nextTick: async () => {}, rootElement: () => ({ querySelectorAll: () => [box('助理', [300, 32]), box('案件', [400, 668])] }) }
    const up = key => computed[key].call(vm)
    await vm.toggleSection('assistants')
    assert.deepEqual([up('assistantsUp'), up('mattersUp')], [false, true])
    assert.deepEqual(moves.map(move => move.name), ['助理', '助理-list', '案件', '案件-list'])
    assert.deepEqual(moves[0].frames.map(frame => frame.height), ['300px', '32px'])
    assert.deepEqual(moves[1].frames.display, ['block', 'block'])
    assert.equal(moves[0].time.duration, 180)
    // 搜索时两段都摊开，点标题不改记下的
    vm.searching = true
    assert.equal(up('assistantsUp'), true)
    await vm.toggleSection('assistants')
    vm.searching = false
    assert.deepEqual(store.shut, { assistants: true })
    assert.equal(up('assistantsUp'), false)
    const first = [...moves]
    reduced = true
    await vm.toggleSection('assistants')
    assert.ok(first.every(move => move.cancelled), '中途再点，先停掉上一次')
    assert.equal(moves.length, 4)
    assert.equal(up('assistantsUp'), true)
  } finally { Object.assign(globalThis, before) }
})

test('上一条、下一条按左栏所见次序走：助理在前，收着的案件跳过，到头绕回，没在看的从头或从尾起', () => {
  const { methods } = sidebar()({})
  const sent = []
  const vm = { assistantsShown: true, assistantsUp: true, mattersUp: true, searching: false, activeAssistantId: null, shownConversationId: 'b', assistantRows: [{ id: 1 }, { id: 2 }],
    shownRows: [{ id: 5, open: true, shown: [{ conversationId: 'a' }, { conversationId: 'b' }] }, { id: 6, open: false, shown: [{ conversationId: 'x' }] }, { id: 7, open: true, shown: [{ conversationId: 'c' }] }],
    $refs: {}, $nextTick() {}, $emit: (name, value) => sent.push(value.conversationId || value), ...methods }
  vm.step(1); vm.step(-1)
  vm.shownConversationId = 'c'; vm.step(1)
  vm.shownConversationId = ''; vm.activeAssistantId = 1; vm.step(-1); vm.step(1)
  vm.activeAssistantId = null; vm.step(1); vm.step(-1)
  assert.deepEqual(sent, ['c', 'a', 1, 'c', 2, 1, 'c'])
  // 搜索时回车打开第一条；没在搜、选字途中不动
  vm.openFirst({}); vm.searching = true; vm.openFirst({ isComposing: true }); vm.openFirst({})
  assert.equal(sent.length, 8)
  Object.assign(vm, { assistantsShown: false, mattersUp: false })
  vm.step(1); vm.openFirst({})
  assert.equal(sent.length, 8)
})

test('提示一次排在布局改完之后出：同一拍里出，会被 viewMode 的监听当成旧提示收掉', () => {
  assert.match(overview, /viewMode\(\) \{ this\.firmNudge = false/)
  assert.match(overview, /await this\.\$nextTick\(\)[^\n]*\n\s*this\.nudgeFirmLayout\(\)/)
})

test('Quickstart 示例案卷在「事务所」下无论 loadProjectInfo 与 switchViewMode 谁先返回，右侧文件栏均保持展开（R2-1）', async () => {
  const start = overview.indexOf('    async switchViewMode(targetMode, options = {}) {')
  const end = overview.indexOf('    async handleWelcomeStartChat(', start)
  assert.ok(start > 0 && end > start, '应能定位 switchViewMode')
  const switchFn = new Function(
    'normalizeViewMode', 'hasNonWelcomeOpenTabs', 'VIEW_MODE_STORAGE_KEY', 'errorText',
    `return { ${overview.slice(start, end)} }.switchViewMode`,
  )(
    m => (m === 'chat' || m === 'firm' ? m : 'ide'),
    () => false,
    'awd_last_view_mode',
    e => String(e),
  )

  const makePage = () => ({
    ...firmLayoutData(),
    ...firmLayoutMethods,
    viewMode: 'firm',
    hasProject: true,
    isClientView: false,
    assistantVisible: false,
    chatHasCanvasTabs: false,
    chatCanvasOpen: false,
    leftFiles: [],
    rightFiles: [],
    quickstartSampleProject: false,
    get isFirmMode() { return this.viewMode === 'firm' },
    get firmFilesShown() { return firmLayoutComputed.firmFilesShown.call(this) },
    leaveFirmAssistant() {},
    loadChatWorkspaceFiles: async () => {},
    fetchChatHistory: async () => {},
    triggerWorkbenchResize() {},
    $nextTick(fn) { fn?.() },
  })

  const beforeUni = globalThis.uni
  globalThis.uni = { setStorageSync() {}, showToast() {} }
  try {
    // 场景 A：loadProjectInfo 先返回（watcher 先打开文件栏），随后 switchViewMode('firm') 执行
    const a = makePage()
    a.quickstartSampleProject = true
    a.maybeRevealQuickstartFiles()
    assert.equal(a.firmFilesShown, true)
    await switchFn.call(a, 'firm')
    assert.equal(a.chatCanvasOpen, true)
    assert.equal(a.firmFilesOpen, true)
    assert.equal(a.firmFilesShown, true)

    // 场景 B：switchViewMode('firm') 先执行，随后 loadProjectInfo 返回触发 maybeRevealQuickstartFiles
    const b = makePage()
    await switchFn.call(b, 'firm')
    b.quickstartSampleProject = true
    b.maybeRevealQuickstartFiles()
    assert.equal(b.chatCanvasOpen, true)
    assert.equal(b.firmFilesOpen, true)
    assert.equal(b.firmFilesShown, true)
  } finally {
    globalThis.uni = beforeUni
  }
})
