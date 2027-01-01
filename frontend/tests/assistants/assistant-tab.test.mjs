// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 助理标签（dev-board#2588）：打开 / 聚焦已有 / 快照恢复 / 被删丢弃 / 右栏收起与恢复 / rail 门。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse as parseSfc } from 'vue/compiler-sfc'
import { parse as parseJs } from '@babel/parser'
import { assistantTabMethods, assistantTabData, assistantTabComputed } from '../../src/pages/project-overview/assistantTab.js'
import { serialize, serializeTab, restore, snapshotFileIds, snapshotHasAssistants, tabSnapshotMethods, SINGLETON_TAB_TYPES } from '../../src/pages/project-overview/tabSnapshot.js'
import { NON_FILE_TAB_TYPES, fileKindClass } from '../../src/pages/project-overview/fileKind.js'
import { isContextEligibleTab, isAssistantFileInFront } from '../../src/pages/project-overview/activeTabContext.js'
import { chatOpeningMethods } from '../../src/pages/project-overview/chatOpening.js'
import { isPaneAllowedWithoutProject } from '../../src/pages/project-overview/noProjectShell.js'
import { AVATAR_TONES, parseAvatar, formatAvatar } from '../../src/utils/assistantAvatar.js'
import { COMMANDS, isEnabled } from '../../src/config/commands/index.js'
import { createRestartRecovery } from '../../src/pages/project-overview/restartRecovery.js'
import { isSwitchAccountChoice } from '../../src/utils/officialImageConfirm.js'
import { normalizeMessageTarget } from '../../src/utils/messageTargets.js'
import { beginChatSubmission, failChatSubmission, shouldClearChatDraft } from '../../src/composables/chatSubmissionState.mjs'

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const mine = (extra = {}) => ({ id: 1, name: '我的助理', isDefault: true, homeProjectId: 900, pendingCount: 2, ...extra })
const other = (extra = {}) => ({ id: 2, name: '诉讼助理', homeProjectId: 901, pendingCount: 1, ...extra })
const tick = () => new Promise(resolve => setImmediate(resolve))

function workbench({ list = [mine(), other()], api = {}, ...extra } = {}) {
  const calls = []
  const wb = {
    ...assistantTabData(), assistantsAvailable: true, hasProject: true, projectId: 3, isChatMode: false,
    leftFiles: [], rightFiles: [], activeFileIdLeft: null, activeFileIdRight: null, focusedPane: 'left', splitMode: false,
    showAiPanel: true, aiPanelMounted: true, rightPaneKey: 'ai', $refs: {}, panelAutoCollapsed: { tree: false, ai: false }, narrowLayoutApplying: false,
    $t: key => key, $nextTick: fn => fn && fn(), triggerWorkbenchResize() {}, isActiveOverviewInstance: () => true,
    ...assistantTabMethods,
    list, calls,
    ...extra,
  }
  wb.assistantsApi = () => ({
    listAssistants: async () => { calls.push('list'); return { assistants: wb.list.map(item => ({ ...item })), pendingTotal: wb.list.reduce((sum, item) => sum + item.pendingCount, 0) } },
    deleteAssistant: async id => { calls.push(['delete', id]); wb.list = wb.list.filter(item => item.id !== id) },
    getProject: async id => { calls.push(['project', id]); return { id, projectType: Number(id) >= 900 ? 'ASSISTANT' : 'BLANK' } },
    createAssistant: async draft => { const made = other({ id: 7, name: draft.name, pendingCount: 0 }); wb.list = [...wb.list, made]; return made },
    ...api,
  })
  return wb
}

test('每个助理一个标签：打开第二次只聚焦，不同助理各开各的；都不是文档', async () => {
  const wb = workbench()
  await wb.openAssistantTab(1)
  await wb.openAssistantTab(2)
  await wb.openAssistantTab(1)
  assert.deepEqual(wb.leftFiles.map(tab => [tab.id, tab.tabType, tab.name]), [['assistant:1', 'assistant', '我的助理'], ['assistant:2', 'assistant', '诉讼助理']])
  assert.equal(wb.activeFileIdLeft, 'assistant:1')
  assert.ok(!SINGLETON_TAB_TYPES.includes('assistant'))
  assert.ok(NON_FILE_TAB_TYPES.includes('assistant'))
  assert.equal(fileKindClass('md', 'assistant'), '')
  assert.equal(isContextEligibleTab(wb.leftFiles[0]), false)
})

test('默认助理没改过名：清单与标签跟着界面语言，切语言就地换；改过名、别的助理的不动', async () => {
  let name = 'マイアシスタント'
  const wb = workbench({ list: [mine({ name: 'My assistant' }), other({ name: 'My assistant' })], $t: key => key === 'assistants.defaultName' ? name : key })
  wb.nameAssistants()
  await wb.openAssistantTab(1)
  await wb.openAssistantTab(2)
  const shown = () => [wb.assistantState.items.map(item => item.name), wb.leftFiles.map(tab => tab.name)]
  assert.deepEqual(shown(), [['マイアシスタント', 'My assistant'], ['マイアシスタント', 'My assistant']])
  name = 'مساعدي'
  wb.nameAssistants()
  assert.deepEqual(shown(), [['مساعدي', 'My assistant'], ['مساعدي', 'My assistant']])
  wb.patchAssistant({ id: 1, avatar: 'plum:A' })
  assert.equal(wb.assistantById(1).name, 'مساعدي', '改别的不影响名字')
  wb.patchAssistant({ id: 1, name: '小林' })
  name = 'Mon assistant'
  wb.nameAssistants()
  assert.deepEqual(shown(), [['小林', 'My assistant'], ['小林', 'My assistant']])
  assert.match(read('pages/project-overview/project-overview.vue'), /refreshLocalizedLabels\(\) \{\n.*\n\s+this\.nameAssistants\(\)/, '切语言时走一次')
})

test('默认助理头像上的首字跟着显示的名字；自己选的字、改过名的、别的助理的不动', async () => {
  let name = 'Mon assistant'
  const wb = workbench({ list: [mine({ avatar: 'plum:我' }), other({ avatar: 'pine:我', name: '我的助理' })], $t: key => key === 'assistants.defaultName' ? name : key })
  await wb.refreshAssistants()
  const avatars = () => wb.assistantState.items.map(item => item.avatar)
  assert.deepEqual(avatars(), ['plum:M', 'pine:我'])
  name = 'アシスタント'
  wb.nameAssistants()
  assert.deepEqual(avatars(), ['plum:ア', 'pine:我'], '切换语言再跟一次，色调留着')
  wb.patchAssistant({ id: 1, avatar: 'plum:律' })
  assert.deepEqual(avatars(), ['plum:律', 'pine:我'])
  wb.patchAssistant({ id: 1, name: '小林', avatar: 'plum:我' })
  assert.deepEqual(avatars(), ['plum:我', 'pine:我'])
})

test('已在右栏的助理就地聚焦；深链给了不存在的 id 或没给，打开默认助理', async () => {
  const wb = workbench({ rightFiles: [{ id: 'assistant:2', tabType: 'assistant', assistantId: 2, name: '诉讼助理' }] })
  await wb.openAssistantTab('2')
  assert.equal(wb.leftFiles.length, 0)
  assert.equal(wb.activeFileIdRight, 'assistant:2')
  assert.equal(wb.focusedPane, 'right')
  assert.equal(wb.splitMode, true)
  const fresh = workbench()
  await fresh.openAssistantTab(99)
  assert.equal(fresh.activeFileIdLeft, 'assistant:1')
  await fresh.openAssistantTab(null, { page: 'assignments' })
  assert.deepEqual(fresh.leftFiles[0].assistantTarget, { page: 'assignments', draft: '' })
})

test('不是桌面端或是客户视角：什么也不开，也不发请求', async () => {
  const wb = workbench({ assistantsAvailable: false })
  assert.equal(await wb.openAssistantTab(1), false)
  assert.equal(await wb.refreshAssistants(), false)
  assert.deepEqual(wb.calls, [])
  assert.deepEqual(wb.leftFiles, [])
})

test('对话模式下打开助理先回工作台：一个画面只有一个对话', async () => {
  const modes = []
  const wb = workbench({ isChatMode: true, switchViewMode: mode => modes.push(mode) })
  await wb.openAssistantTab(1)
  assert.deepEqual(modes, ['ide'])
})

test('快照：只存认得出助理的字段，两个助理都恢复，无项目态也恢复，删掉的丢弃', () => {
  const tabs = [1, 2].map(id => ({ id: 'assistant:' + id, tabType: 'assistant', assistantId: id, name: 'A' + id, assistantDraft: '没发的话', assistantPage: 'memory' }))
  // A14：没发出去的草稿跟着快照走；别的一次性字段（停在哪一页）照旧不存
  assert.deepEqual(serializeTab(tabs[0]), { id: 'assistant:1', tabType: 'assistant', assistantId: 1, name: 'A1', assistantDraft: '没发的话' })
  assert.deepEqual(serializeTab({ ...tabs[0], assistantDraft: '' }), { id: 'assistant:1', tabType: 'assistant', assistantId: 1, name: 'A1' })
  assert.equal(serializeTab({ id: 'assistant:x', tabType: 'assistant', assistantId: 'x' }), null)
  const snap = serialize(tabs, [], 'assistant:2', null)
  assert.ok(snapshotHasAssistants(snap))
  assert.deepEqual(restore(snap, { hasProject: false }).leftFiles.map(tab => [tab.id, tab.assistantDraft]), [['assistant:1', '没发的话'], ['assistant:2', '没发的话']])
  const kept = restore(snap, { hasProject: false, assistantExists: id => id === 1 })
  assert.deepEqual(kept.leftFiles.map(tab => tab.id), ['assistant:1'])
  assert.equal(kept.activeLeft, 'assistant:1')
})

test('恢复时核对清单：删掉的不恢复；清单读不到时先留着，读到之后再关', async () => {
  const snap = serialize([1, 2].map(id => ({ id: 'assistant:' + id, tabType: 'assistant', assistantId: id, name: 'A' + id })), [], 'assistant:2', null)
  const host = extra => workbench({ ...tabSnapshotMethods, hasProject: false, $tabStorage: { getStorageSync: () => snap, setStorageSync() {} }, scheduleTabSnapshotSave() {}, ...extra })
  const wb = host({ list: [mine({ name: '新名字' })] })
  await wb.restoreTabSnapshot()
  assert.deepEqual(wb.leftFiles.map(tab => [tab.id, tab.name]), [['assistant:1', '新名字']])

  let down = true
  const offline = host()
  offline.assistantsApi = () => ({ listAssistants: async () => { if (down) throw new Error('down'); return { assistants: [mine()], pendingTotal: 0 } } })
  await offline.restoreTabSnapshot()
  assert.equal(offline.leftFiles.length, 2)
  down = false
  await offline.refreshAssistants()
  assert.deepEqual(offline.leftFiles.map(tab => tab.id), ['assistant:1'])
  assert.equal(offline.activeFileIdLeft, 'assistant:1')
})

test('清单读失败保留上一次的助理与角标；回包形状不对不当成「全没了」', async () => {
  const wb = workbench()
  await wb.openAssistantTab(1)
  for (const listAssistants of [async () => { throw new Error('x') }, async () => ({})]) {
    wb.assistantsApi = () => ({ listAssistants })
    assert.equal(await wb.refreshAssistants(), false)
    assert.equal(wb.assistantState.pendingTotal, 3)
    assert.equal(wb.leftFiles.length, 1)
    assert.ok(wb.assistantState.error)
  }
})

test('决定之后角标立刻变，在途的旧回包不把它改回去', async () => {
  const wb = workbench()
  await wb.refreshAssistants()
  let release
  wb.assistantsApi = () => ({ listAssistants: () => new Promise(resolve => { release = () => resolve({ assistants: [mine()], pendingTotal: 3 }) }) })
  const stale = wb.refreshAssistants()
  wb.adjustAssistantPending(1, -1)
  assert.equal(wb.assistantState.pendingTotal, 2)
  assert.equal(wb.assistantById(1).pendingCount, 1)
  release(); await stale
  assert.equal(wb.assistantState.pendingTotal, 2)
})

test('新建直接打开并落在对话；删除关掉它的标签', async () => {
  const wb = workbench()
  await wb.createAssistant({ name: '合同助理' })
  const tab = wb.leftFiles.find(item => item.id === 'assistant:7')
  assert.equal(tab.name, '合同助理')
  assert.equal(tab.assistantTarget.page, 'chat')
  await wb.openAssistantTab(1)
  await wb.removeAssistant(7)
  assert.deepEqual(wb.leftFiles.map(item => item.id), ['assistant:1'])
})

test('改名就地反映到清单与标签', async () => {
  const wb = workbench()
  await wb.openAssistantTab(1)
  wb.patchAssistant({ id: 1, name: '小林' })
  assert.equal(wb.leftFiles[0].name, '小林')
  assert.equal(wb.assistantById(1).name, '小林')
})

test('点 rail：只有一个助理时直接打开；多个只列出来；左栏又收起了不打开', async () => {
  const one = workbench({ list: [mine()], leftPaneKey: 'assistants', sidebarCollapsed: false })
  await one.openOnlyAssistant(); await tick()
  assert.equal(one.activeFileIdLeft, 'assistant:1')
  const two = workbench({ leftPaneKey: 'assistants', sidebarCollapsed: false })
  await two.openOnlyAssistant(); await tick()
  assert.equal(two.leftFiles.length, 0)
  const closed = workbench({ list: [mine()], leftPaneKey: 'assistants', sidebarCollapsed: true })
  await closed.openOnlyAssistant(); await tick()
  assert.equal(closed.leftFiles.length, 0)
})

test('画面里有助理时收起右栏，离开恢复原样；本来就关着的不打开', () => {
  const wb = workbench()
  wb.syncAiPanelForAssistant(true)
  assert.equal(wb.showAiPanel, false)
  assert.equal(wb.aiPanelMounted, true, '右栏实例不卸载')
  wb.syncAiPanelForAssistant(false)
  assert.equal(wb.showAiPanel, true)
  const closed = workbench({ showAiPanel: false })
  closed.syncAiPanelForAssistant(true)
  closed.syncAiPanelForAssistant(false)
  assert.equal(closed.showAiPanel, false)
})

test('右栏恢复时窗口已经变窄：按让位规则再排一次；窄窗口自动收起的也算「原来开着」', () => {
  const planned = []
  const wb = workbench({ showAiPanel: false, panelAutoCollapsed: { tree: false, ai: true }, narrowLayoutGeometry: () => ({ layoutWidth: 800 }), applyNarrowLayout: g => planned.push(g) })
  wb.syncAiPanelForAssistant(true)
  assert.equal(wb.panelAutoCollapsed.ai, false, '助理在焦点时窗口变宽不会自己弹回来')
  wb.syncAiPanelForAssistant(false)
  assert.equal(wb.showAiPanel, true)
  assert.deepEqual(planned, [{ layoutWidth: 800 }])
  assert.equal(wb.narrowLayoutApplying, false)
})

test('助理提到的文件：先看当前案件，再找它负责的案件，不找范围外的', async () => {
  const asked = [], opened = []
  const wb = workbench({ openFileInMatter: (...args) => opened.push(args) })
  wb.assistantsApi = () => ({
    getAssistantMatters: async () => ({ matters: [{ projectId: 3, covered: true }, { projectId: 4, covered: false }, { projectId: 5, covered: true }] }),
    getFileDetail: async (projectId, fileId) => { asked.push(projectId); if (projectId !== '5') throw new Error('404'); return { id: fileId } },
  })
  await wb.openAssistantFile(1, { name: 'a.docx', fileId: 88 })
  assert.deepEqual(asked, ['3', '5'])
  assert.deepEqual(opened, [[88, '5']])
})

// dev-board#2588 走查：助理写的文件在它的隐藏工作区里，点卡片说「未找到文件」，别处也没有入口。
test('助理写的文件：就地开成标签，编辑器用它的工作区；不切项目，也不当成当前案件的文档', async () => {
  const opened = [], moved = [], asked = []
  const wb = workbench({ canWriteProject: false, openFile: file => opened.push(file), openFileInMatter: (...args) => moved.push(args) })
  await wb.refreshAssistants()
  wb.assistantsApi = () => ({
    getAssistantMatters: async () => ({ matters: [] }),
    getFileDetail: async (projectId, fileId) => { asked.push(projectId); if (projectId !== 900) throw new Error('404'); return { data: { id: Number(fileId), name: '回函.docx', fileType: 'docx', projectId: 900 } } },
  })
  for (const fileType of ['docx', 'pptx', 'xlsx', 'pdf']) {
    await wb.openAssistantFile(1, { name: 'x.' + fileType, fileId: 88 })
    const tab = opened.pop()
    assert.deepEqual([tab.id, tab.tabType, tab.workspaceProjectId, tab.assistantId], [88, undefined, 900, 1])
    assert.equal(wb.tabProjectId(tab), 900)
    assert.equal(wb.canWriteTab(tab), true, '本人的工作区能改，与当前案件的权限无关')
    assert.equal(isContextEligibleTab(tab), false)
  }
  assert.deepEqual(asked, [900, 900, 900, 900])
  assert.deepEqual(moved, [])
  assert.equal(wb.projectId, 3)
  assert.equal(wb.tabProjectId({ id: 5 }), 3)
  assert.equal(wb.canWriteTab({ id: 5 }), false)
  assert.match(read('pages/project-overview/project-overview.vue'), /^import \{ showActionToast \} from '@\/utils\/toast\.js'$/m, '宿主给的提示')
  // PDF 预览是绝对定位铺满的：让出上方「存到案件…」那一条
  assert.match(read('components/PdfPreviewPane.vue'), /'has-file-bar': belowBar[\s\S]*\.has-file-bar \{ inset-block-start: 36px/)
  assert.match(read('components/assistants/AssistantFileBar.vue'), /\.afb \{[^}]*height: 36px/)
  // 四类文件的编辑器 / 预览都从标签取项目，没有一处还写死当前项目
  const page = read('pages/project-overview/project-overview.vue')
  for (const name of ['LibreOfficeEditor', 'PlainTextEditor', 'DrawioEditor']) {
    for (const [, attrs] of page.matchAll(new RegExp('<' + name + '\\b([\\s\\S]*?)/>', 'g'))) {
      assert.match(attrs, /:project-id="tabProjectId\(/, name)
      if (attrs.includes(':can-write')) assert.match(attrs, /:can-write="canWriteTab\(/, name)
    }
  }
  for (const name of ['PdfPreviewPane', 'FilePreview']) assert.match(page, new RegExp('<' + name + '\\b[\\s\\S]{0,420}?:project-id="\\w+\\.projectId \\|\\| projectId"'), name)
})

test('助理写的文件的标签跟着快照走：无项目态也恢复，不拿当前项目核对；助理删了就不恢复', () => {
  const tab = { id: 88, name: '回函.docx', fileType: 'docx', projectId: 900, workspaceProjectId: 900, assistantId: 1 }
  const snap = serialize([tab, { id: 5, name: 'a.docx', fileType: 'docx' }], [], 88, null)
  assert.deepEqual(snapshotFileIds(snap), ['5'])
  assert.ok(snapshotHasAssistants(snap))
  const [back] = restore(snap, { hasProject: false, assistantExists: () => true }).leftFiles
  assert.deepEqual([back.id, back.projectId, back.workspaceProjectId, back.assistantId], [88, 900, 900, 1])
  assert.deepEqual(restore(snap, { projectId: 3, fileExists: id => id === 5, assistantExists: () => true }).leftFiles.map(file => [file.id, file.projectId]), [[88, 900], [5, 3]])
  assert.deepEqual(restore(snap, { projectId: 3, assistantExists: () => false }).leftFiles.map(file => file.id), [5])
})

function saving({ matters, save, ...extra } = {}) {
  const log = [], wb = workbench({
    flushEditorsBeforeDelete: async ids => { log.push(['flush', ...ids]); return [] },
    showActionToast: options => log.push(['toast', options]), assistantFailed: (error, key) => log.push(['failed', key]),
    openFileInMatter: (...args) => log.push(['open', ...args]), onSaveFileToVault: file => log.push(['vault', file]),
    $refs: { matterMenu: { open: options => log.push(['menu', options]) }, fileTree: { loadFiles: () => log.push(['tree']) } }, ...extra })
  wb.assistantsApi = () => ({
    getAssistantMatters: async () => ({ matters }),
    saveAssistantFileToMatter: save || (async (id, fileId, projectId) => { log.push(['save', id, fileId, projectId]); return { fileId: 91, name: '回函.docx', projectId, projectName: '甲案' } }),
  })
  return { wb, log }
}
const FILE = { fileId: 88, name: '回函.docx' }

test('存到案件：只负责一个就直接存；先落盘再复制；说存到了哪，能点开；当前案件的文件列表跟着刷新', async () => {
  const tab = { id: 88, workspaceProjectId: 900 }
  const { wb, log } = saving({ matters: [{ projectId: 3, name: '甲案', covered: true, writable: true }, { projectId: 4, name: '乙案', covered: false, writable: true }, { projectId: 5, name: '只能看的', covered: true, writable: false }], leftFiles: [tab] })
  await wb.assistantFileAction(1, { action: 'save-matter', file: FILE })
  assert.deepEqual(log.map(item => item[0]), ['flush', 'save', 'tree', 'toast'])
  assert.deepEqual(log[1], ['save', 1, 88, 3])
  assert.equal(tab.savedToMatter.projectName, '甲案')
  const toast = log[3][1]
  assert.deepEqual([toast.title, toast.actionText, toast.sticky], ['assistants.file.saved', 'common.open', undefined])
  toast.onTap()
  assert.deepEqual(log.at(-1), ['open', 91, 3])
  wb.activeFileLeft = tab; log.length = 0
  await wb.saveFileToMatter(1, FILE, 3)
  assert.ok(!log.some(item => item[0] === 'toast'), '正看着这份文件：上方那一条已经写了')
})

test('存到案件：几个就让选，当前案件排第一；没有负责的案件说一句；存不上说一句，连点只存一次', async () => {
  const matters = [{ projectId: 4, name: '乙案', covered: true, writable: true }, { projectId: 3, name: '甲案', covered: true, writable: true }, { projectId: 5, name: '只能看的', covered: true, writable: false }]
  const { wb, log } = saving({ matters })
  await wb.assistantFileAction(1, { action: 'save-matter', file: FILE, anchor: 'btn' })
  assert.deepEqual([log[0][1].actions, log[0][1].anchor], [[{ key: '3', label: '甲案', title: '甲案' }, { key: '4', label: '乙案', title: '乙案' }], 'btn'])
  await Promise.all([wb.onMatterPicked('4'), wb.saveFileToMatter(1, FILE, '4')])
  assert.deepEqual(log.filter(item => item[0] === 'save'), [['save', 1, 88, '4']])
  assert.ok(!log.some(item => item[0] === 'tree'), '不是当前案件')

  const shown = []
  globalThis.uni = { showToast: options => shown.push(options.title) }
  try { await saving({ matters: matters.slice(2) }).wb.assistantFileAction(1, { action: 'save-matter', file: FILE }) } finally { delete globalThis.uni }
  assert.deepEqual(shown, ['assistants.file.noMatter'])

  const broken = saving({ matters: matters.slice(0, 1), save: async () => { throw new Error('x') } })
  await broken.wb.assistantFileAction(1, { action: 'save-matter', file: FILE })
  assert.deepEqual(broken.log.at(-1), ['failed', 'assistants.saveFailed'])
  const dirty = saving({ matters: matters.slice(0, 1), flushEditorsBeforeDelete: async () => ['回函.docx'] })
  await dirty.wb.assistantFileAction(1, { action: 'save-matter', file: FILE })
  assert.deepEqual(dirty.log.map(item => item[0]), ['failed'], '开着的改动没落盘：不拿旧内容去存')
})

test('S1 存过以后文件又存了改动：撤掉「已存到」；复制的当口改的也算；别的文件存了不算', async () => {
  const tab = { id: 88, workspaceProjectId: 900, assistantId: 1 }
  const { wb } = saving({ matters: [{ projectId: 3, name: '甲案', covered: true, writable: true }], leftFiles: [tab] })
  await wb.saveFileToMatter(1, FILE, 3)
  assert.equal(tab.savedToMatter.projectName, '甲案')
  wb.onWorkspaceFileSaved({ projectId: 3, fileId: 88 })
  wb.onWorkspaceFileSaved({ projectId: '900', fileId: 89 })
  assert.ok(tab.savedToMatter)
  wb.onWorkspaceFileSaved({ projectId: '900', fileId: '88' })
  assert.equal(tab.savedToMatter, null)

  const api = wb.assistantsApi()
  wb.assistantsApi = () => ({ ...api, saveAssistantFileToMatter: async (...args) => { wb.onWorkspaceFileSaved({ projectId: 900, fileId: 88 }); return api.saveAssistantFileToMatter(...args) } })
  await wb.saveFileToMatter(1, FILE, 3)
  assert.equal(tab.savedToMatter, null, '案件里那份是改动之前的')

  // 编辑器与文本编辑器存完都发这个事件；工作台收着
  const handlers = {}
  globalThis.uni = { $on: (name, fn) => { handlers[name] = fn }, $off: name => { delete handlers[name] } }
  globalThis.document = { hidden: false }
  try {
    tab.savedToMatter = { fileId: 1 }
    wb.startAssistants()
    handlers['awd:file-saved']({ projectId: 900, fileId: 88 })
    assert.equal(tab.savedToMatter, null)
    wb.stopAssistants()
    assert.equal(handlers['awd:file-saved'], undefined)
  } finally { delete globalThis.uni; delete globalThis.document }
  for (const editor of ['LibreOfficeEditor', 'PlainTextEditor']) assert.match(read('components/' + editor + '.vue'), /uni\.\$emit\('awd:file-saved', \{ projectId: \w+, fileId/)
})

test('S1 「已存到」跟着标签快照走；形状不对的不带', () => {
  const tab = { id: 88, name: '回函.docx', fileType: 'docx', workspaceProjectId: 900, assistantId: 1, savedToMatter: { fileId: 91, name: '回函.docx', projectId: 3, projectName: '甲案' } }
  const back = restore(serialize([tab], [], 88, null), { hasProject: false, assistantExists: () => true }).leftFiles[0]
  assert.deepEqual(back.savedToMatter, { fileId: 91, projectId: 3, projectName: '甲案' })
  assert.equal('savedToMatter' in serializeTab({ ...tab, savedToMatter: null }), false)
  assert.equal('savedToMatter' in serializeTab({ ...tab, savedToMatter: { fileId: 'x', projectId: 3 } }), false)
})

test('B3 助理删掉以后：它写的文件的标签一起关掉，没存的改动不再去写；别的标签不动', async () => {
  const dropped = []
  const wb = workbench({
    leftFiles: [{ id: 5, name: '案件的.docx' }, { id: 88, workspaceProjectId: 901, assistantId: 2 }, { id: 89, workspaceProjectId: 900, assistantId: 1 }], activeFileIdLeft: 88,
    _libreRefs: { 'left:88': { discardPendingSave: () => dropped.push(88) }, 'left:89': { discardPendingSave: () => dropped.push(89) } },
    evictPdfKeepAlive: (...args) => dropped.push(args),
  })
  await wb.refreshAssistants()
  assert.equal(wb.leftFiles.length, 3)
  globalThis.uni = { $emit() {} }
  try { await wb.removeAssistant(2) } finally { delete globalThis.uni }
  assert.deepEqual(wb.leftFiles.map(tab => tab.id), [5, 89])
  assert.equal(wb.activeFileIdLeft, 89)
  assert.deepEqual(dropped, [88, ['left', 88]])
})

test('N3 上方那一条不在了，PDF 就不再让出它的高度', () => {
  const wb = workbench()
  wb.assistantState.items = [mine()]
  assert.equal(wb.hasAssistantBar({ id: 88, workspaceProjectId: 900, assistantId: 1 }), true)
  assert.equal(wb.hasAssistantBar({ id: 88, workspaceProjectId: 901, assistantId: 2 }), false, '助理不在，也没存过')
  assert.equal(wb.hasAssistantBar({ id: 88, workspaceProjectId: 901, assistantId: 2, savedToMatter: { fileId: 1 } }), true)
  assert.equal(wb.hasAssistantBar({ id: 5 }), false)
  assert.equal(wb.hasAssistantBar(null), false)
  const page = read('pages/project-overview/project-overview.vue')
  assert.equal(page.match(/<PdfPreviewPane\b[\s\S]{0,700}?:below-bar="hasAssistantBar\(file\)"/g).length, 2)
  assert.equal(page.match(/<AssistantFileBar v-if="hasAssistantBar\(activeFile(Left|Right)\)"/g).length, 2)
})

// B1：案件对话开着、助理的文件在焦点。后端没有当前文档可给，命令不带 targetFileId，只有派发这一刻拦得住。
const agentSource = read('pages/project-overview/agentClientActions.js').replace(/^import .*$/gm, '').replace('export function shouldFlushDocStream', 'function shouldFlushDocStream').replace('export const agentClientActionMethods = {', 'return {')
function agent(fileId, tabs) {
  const ran = [], replies = [], notices = []
  const methods = new Function('sendEditorResult', 'isDocMutatingAction', 'actionBudgetMs', 'uni', 'agentPdfExportResult', agentSource)(async (...args) => replies.push(args), () => false, () => 11000, { showToast() {} }, () => ({ success: true }))
  const vm = { ...methods, projectId: 3, leftFiles: tabs, rightFiles: [], focusedPane: 'left', activeFileIdLeft: fileId, $t: key => key, libreOfficeActive: true,
    libreOfficeExecutor: { executeCommand: async action => { ran.push(action); return { success: true, text: '正文', bytes: new Uint8Array(1) } } },
    resolveLibreExecutorFileId: executor => (executor ? String(fileId) : null) }
  vm.$refs = { chatInterface: { addContextNotice: (...args) => notices.push(args) } }
  // 用户点发送时开着的就是这一份
  vm.noteAgentTurnFile({ action: 'agent_turn_sent', conversationId: 'c', requestId: 'sent', fileId })
  return { vm, ran, replies, notices }
}
for (const [name, actions] of Object.entries({
  'Word': ['get_document_text', 'replace_paragraph', 'export_pdf'],
  'Excel': ['sheet_get_overview', 'sheet_set_cells'],
  'PPT': ['slide_get_overview', 'slide_set_text'],
})) {
  test('B1 案件对话读不到、也改不了助理的文件：' + name, async () => {
    for (const action of actions) {
      const command = { tool: 'editor_command', action, params: {}, conversationId: 'c', requestId: 'r', editorRunId: 'run' }
      const mine = agent(88, [{ id: 5 }, { id: 88, workspaceProjectId: 900, assistantId: 1 }])
      await mine.vm.handleEditorCommand(command)
      assert.deepEqual(mine.ran, [], action)
      assert.deepEqual([mine.replies.length, mine.replies[0][2]], [1, false], '当场回绝')
      assert.equal(mine.replies[0][4], 'assistants.file.notInMatter', '给模型的是实情，不是「请先打开一个文档」')
      assert.deepEqual(mine.notices, [[{ kind: 'assistant_file' }, 'c']], '对话里也有一行')
      const matter = agent(5, [{ id: 5 }, { id: 88, workspaceProjectId: 900, assistantId: 1 }])
      await matter.vm.handleEditorCommand(command)
      assert.deepEqual(matter.ran, [action], '案件自己的文档照常')
      assert.deepEqual(matter.notices, [])
      // 命令指明了案件文档、而律师切到了助理的文件：不是要改助理的文件，照旧说
      const aimed = agent(88, [{ id: 5 }, { id: 88, workspaceProjectId: 900, assistantId: 1 }])
      await aimed.vm.handleEditorCommand({ ...command, targetFileId: 5 })
      assert.deepEqual([aimed.ran, aimed.replies[0][4], aimed.notices], [[], '编辑器未就绪，请先打开一个文档', []])
    }
  })
}

test('B1 流式写入同样不落到助理的文件上，没有目标 id 时也不行', async () => {
  const mine = agent(88, [{ id: 88, workspaceProjectId: 900 }])
  assert.equal(mine.vm.docStreamBlockReason(), 'assistants.file.notInMatter')
  mine.vm._docStreamTargetFileId = 5
  assert.notEqual(mine.vm.docStreamBlockReason(), 'assistants.file.notInMatter')
  assert.equal(agent(5, [{ id: 88, workspaceProjectId: 900 }]).vm.docStreamBlockReason(), null)
})

test('B1 PDF：没有编辑器执行器，案件对话只能按文件编号在本案里找；预览里没有交给 AI 的入口', async () => {
  const pdf = agent(88, [{ id: 88, name: 'a.pdf', workspaceProjectId: 900 }])
  Object.assign(pdf.vm, { libreOfficeExecutor: null, libreOfficeActive: false })
  await pdf.vm.handleEditorCommand({ action: 'get_document_text', params: {}, conversationId: 'c', requestId: 'r' })
  assert.equal(pdf.replies[0][2], false)
  assert.equal(pdf.replies[0][4], '编辑器未就绪，请先打开一个文档')
  pdf.vm.assistantFileOpen = true
  await pdf.vm.handleEditorCommand({ action: 'get_document_text', params: {}, conversationId: 'c', requestId: 'r' })
  assert.equal(pdf.replies[1][4], 'assistants.file.notInMatter')
  const pane = read('components/PdfPreviewPane.vue')
  assert.ok(!/ai-prompt|AI_PROMPT_EVENT/.test(pane))
})

function pageMethod(name, deps) {
  const page = read('pages/project-overview/project-overview.vue')
  const head = page.match(new RegExp('\\n    (async )?' + name + '\\(([^)]*)\\) \\{\\n'))
  const start = head.index + head[0].length
  return new Function(...Object.keys(deps), `return ${head[1] || ''}function (${head[2]}) {${page.slice(start, page.indexOf('\n    },\n', start))}\n}`)(...Object.values(deps))
}

test('B1 眼前开着助理的文件：发给 AI 的是「开着助理的文件」，不是「没有文档」', () => {
  const mine = { id: 88, workspaceProjectId: 900 }, matter = { id: 5 }
  assert.equal(isAssistantFileInFront({ focusedPane: 'left', activeFileLeft: mine }), true)
  assert.equal(isAssistantFileInFront({ focusedPane: 'right', activeFileLeft: mine, activeFileRight: { id: 'web', tabType: 'web' } }), false)
  assert.equal(isAssistantFileInFront({ focusedPane: 'right', activeFileLeft: matter, activeFileRight: mine }), false, '旁边的案件文档就是当前文档')
  assert.equal(isAssistantFileInFront({ focusedPane: 'left', activeFileLeft: matter }), false)
  assert.equal(isAssistantFileInFront({}), false)
  const chat = read('components/ChatInterface.vue'), page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /:assistant-file-open="assistantFileOpen"/)
  assert.match(chat, /case 'assistant_file': return t\('assistants\.file\.notInMatter'\)/)
})

// ChatInterface 的 setup 里取出真的函数来跑：发送路径都要经过同一个 sendMessage 包装
const chatScript = parseSfc(read('components/ChatInterface.vue')).descriptor.script.content
const chatSetup = parseJs(chatScript, { sourceType: 'module' }).program.body.find(node => node.type === 'ExportDefaultDeclaration')
  .declaration.properties.find(node => node.key?.name === 'setup').body.body
const chatFunction = name => {
  const found = chatSetup.flatMap(node => node.type === 'VariableDeclaration' ? node.declarations : []).find(node => node.id?.name === name)?.init
    || chatSetup.find(node => node.type === 'ReturnStatement').argument.properties.find(node => node.key?.name === name)?.value
  assert.ok(found, name)
  return chatScript.slice(found.start, found.end)
}
function chatSender(props) {
  const sent = []
  const scope = {
    props, sendAgentMessage: async options => { sent.push(options); return { status: 'accepted', messageId: 'm' } },
    decisionAssistState: {}, syncDecisionAssistPreference: () => false, beginPptTurn: id => id, isSwitchAccountChoice, t: key => key, uni: { showToast() {}, $emit() {} }, emit() {},
    isStreaming: { value: false }, currentModelId: { value: 'auto' }, currentModeId: { value: 'AGENT' }, currentConversationId: { value: 'c' },
    currentSkillIds: () => [], scrollToBottom() {}, bubbles: { value: [] }, activeDocChip: { value: null }, isContextEligibleTab, isEnglish: () => false,
    formatAskUserAnswer: option => ({ prompt: 'answer', displayText: option.selected[0] }), console: { log() {}, warn() {} },
  }
  const names = ['handleContinue', 'handleArtifactApprove', 'handleQuestionAnswer', 'sendExternalPrompt', 'continueAnswer']
  const run = new Function(...Object.keys(scope), `let lastRunMode = null, externalSending = false
    const continuationMode = ${chatFunction('continuationMode')}
    const sendMessage = ${chatFunction('sendMessage')}
    return { sendMessage, ${names.map(name => `${name}: ${chatFunction(name)}`).join(', ')} }`)(...Object.values(scope))
  return { run, sent }
}

test('B1 眼前开着助理的文件：继续、批准计划、回答提问卡、点文字选项、外部提示词，每条路径都带上', async () => {
  const paths = {
    continue: run => run.handleContinue(),
    approve: run => run.handleArtifactApprove({ id: 1, type: 'plan' }),
    card: run => run.handleQuestionAnswer({ kind: 'ask_user', id: 'q', selected: ['甲'] }),
    option: run => run.handleQuestionAnswer('甲'),
    external: run => run.sendExternalPrompt('核查'),
    resume: run => run.continueAnswer({ isStreaming: false }),
  }
  for (const open of [true, false]) {
    for (const [name, go] of Object.entries(paths)) {
      const { run, sent } = chatSender({ projectId: 3, assistantFileOpen: open })
      await go(run)
      assert.equal(sent.length, 1, name)
      assert.equal(sent[0].assistantFileOpen, open, name)
    }
  }
  assert.equal(chatScript.match(/sendAgentMessage\(/g).length, 1, '没有绕过包装的发送')
})

test('B1 普通发送取开始发送那一刻的快照：上传图片期间切走标签也不变；开没开变了就不是同一次重试', async () => {
  const { run, sent } = chatSender({ projectId: 3, assistantFileOpen: false })
  await run.sendMessage({ prompt: '看这份', assistantFileOpen: true })
  assert.equal(sent[0].assistantFileOpen, true, '明确给的优先于此刻的')
  assert.match(chatScript, /beginChatSubmission\(submissionTracker, \{[\s\S]{0,900}?activeContext,\s+assistantFileOpen: props\.assistantFileOpen,\s+\}/)
  assert.match(chatScript, /submitChatAttempt\(attempt, \(\) => sendMessage\(\{[\s\S]{0,600}?assistantFileOpen: attempt\.assistantFileOpen,/)
  assert.match(chatScript, /const currentDraft = \{[\s\S]{0,900}?assistantFileOpen: attempt\.assistantFileOpen,/)
  let n = 0
  const tracker = {}, id = () => String(++n), draft = { prompt: '看这份', assistantFileOpen: true }
  const first = beginChatSubmission(tracker, draft, id)
  assert.equal(first.assistantFileOpen, true)
  assert.equal(shouldClearChatDraft(first, { ...draft }), true)
  failChatSubmission(tracker, first)
  assert.equal(beginChatSubmission(tracker, { ...draft }, id).clientRequestId, first.clientRequestId)
  const closed = beginChatSubmission(tracker, { ...draft, assistantFileOpen: false }, id)
  assert.notEqual(closed.clientRequestId, first.clientRequestId)
  assert.equal(closed.assistantFileOpen, false)
})

test('B1 那一行提示：挂在最后一条用户消息下面，连着被拦几次也只有一行，别的会话的不显示', async () => {
  const { buildAgentStreamFactory } = await import('../_lib/agent-stream-factory.mjs')
  const stream = buildAgentStreamFactory()
  stream.addContextNotice({ kind: 'assistant_file' })
  stream.bubbles.value.push({ role: 'USER', content: '一' }, { role: 'ASSISTANT', content: '好' }, { role: 'USER', content: '二' }, { role: 'ASSISTANT', content: '' })
  stream.addContextNotice({ kind: 'assistant_file' })
  stream.addContextNotice({ kind: 'assistant_file' })
  assert.deepEqual(stream.bubbles.value.map(b => (b.contextNotices || []).map(n => n.kind)), [[], [], ['assistant_file'], []])
  assert.match(read('components/ChatInterface.vue'), /if \(!conversationId \|\| conversationId === currentConversationId\.value\) addContextNotice\(notice\)/)
})

test('B1 右键「AI 修订」、段落面板「交给 AI」：助理的文件先要存到案件，不发进案件对话', async () => {
  const toasts = [], sent = []
  const run = pageMethod('onEditorAiPrompt', { uni: { showToast: options => toasts.push(options.title) } })
  const wb = { ...chatOpeningMethods, $nextTick: async () => {}, $refs: {}, leftFiles: [{ id: 5 }], rightFiles: [{ id: 88, workspaceProjectId: 900 }], $t: key => key, resolveChatInterface: async () => ({ sendExternalPrompt: async (...args) => sent.push(args) }) }
  await run.call(wb, { prompt: '改短', fileId: 88, selectionText: '第二段' })
  assert.deepEqual([sent, toasts, wb.activeSelection], [[], ['assistants.file.saveFirst'], undefined])
  await run.call(wb, { prompt: '改短', fileId: 5, selectionText: '第二段' })
  assert.equal(sent.length, 1)
})

test('B1 插件面板拿不到助理的文件：当前编辑器与当前文件编号都不给', () => {
  const page = read('pages/project-overview/project-overview.vue')
  const at = page.indexOf('        activeFileId: () => {')
  const activeFileId = new Function(`return ({${page.slice(at, page.indexOf('\n        },\n', at))}\n}}).activeFileId`)
  const ask = tab => activeFileId.call({ focusedPane: 'left', activeFileLeft: tab })()
  assert.equal(ask({ id: 5 }), 5)
  assert.equal(ask({ id: 88, workspaceProjectId: 900 }), undefined)
  const active = pageMethod('getPluginActiveEditor', {})
  const wb = { libreOfficeActive: true, libreOfficeExecutor: {}, leftFiles: [{ id: 88, workspaceProjectId: 900 }], rightFiles: [], resolveLibreExecutorFileId: () => '88' }
  assert.equal(active.call(wb), null)
})

test('S5 看助理文件的时间不计入当前案件：打开、点标签、换窗格、恢复记录都只结束正在计的那一段', () => {
  const log = []
  const tracker = { trackActivePage: (...args) => log.push(['track', args[1], args[3]]), flushActiveSession: () => log.push(['flush']) }
  const assistantFile = { id: 88, name: '回函.docx', fileType: 'docx', workspaceProjectId: 900 }, matterFile = { id: 5, name: 'a.docx', fileType: 'docx' }
  const methodOf = (path, name) => {
    const source = read('pages/project-overview/' + path)
    const head = source.match(new RegExp('\\n    ' + name + '\\(([^)]*(?:\\{\\})?)\\) \\{\\n'))
    const start = head.index + head[0].length
    return new Function('activityTracker', 'uni', `return function (${head[1]}) {${source.slice(start, source.indexOf('\n    },\n', start))}\n}`)(tracker, {})
  }
  const wb = file => ({ project: { id: 3, name: '甲案' }, focusedPane: 'right', splitMode: false, leftFiles: [file], rightFiles: [], activeFileLeft: file, lastActiveIdsByMode: { left: {}, right: {} },
    isBrowserTab: () => false, isFileTypeSupported: () => true, focusPane() {}, saveActiveIdsByMode() {}, ensureActiveTabVisible() {}, $nextTick() {}, $t: key => key })
  const runs = {
    openFile: [methodOf('fileOpenTabs.js', 'openFile'), file => [file]],
    activateTab: [methodOf('fileOpenTabs.js', 'activateTab'), file => [file, 'left']],
    focusPane: [methodOf('tabDragSplit.js', 'focusPane'), () => ['left']],
    trackCurrentTab: [pageMethod('trackCurrentTab', { activityTracker: tracker }), () => []],
  }
  for (const [name, [run, args]] of Object.entries(runs)) {
    for (const [file, expected] of [[assistantFile, [['flush']]], [matterFile, [['track', 5, 3]]]]) {
      log.length = 0
      run.call({ ...wb(file), ...(name === 'trackCurrentTab' ? { focusedPane: 'left' } : {}) }, ...args(file))
      assert.deepEqual(log, expected, name)
    }
  }
})

test('S4 清单读得慢时不叠着读；连着读不到就放慢，读到一次即恢复', async t => {
  t.mock.timers.enable({ apis: ['setInterval'] })
  globalThis.uni = { $on() {}, $off() {} }
  globalThis.document = { hidden: false }
  try {
    let mode = 'ok', reads = 0, release
    const wb = workbench({ leftPaneKey: 'assistants' })
    wb.assistantsApi = () => ({ listAssistants: async () => {
      reads++
      if (mode === 'slow') await new Promise(resolve => { release = resolve })
      if (mode === 'down') throw new Error('down')
      return { assistants: [mine()], pendingTotal: 0 }
    } })
    wb.startAssistants(); await tick()
    const beats = async count => { const seen = []; for (let i = 0; i < count; i++) { const before = reads; t.mock.timers.tick(5000); await tick(); seen.push(reads - before) } return seen }
    mode = 'slow'
    assert.deepEqual(await beats(3), [1, 0, 0], '上一次还在途')
    mode = 'ok'; release(); await tick()
    assert.deepEqual(await beats(2), [1, 1])
    mode = 'down'
    assert.deepEqual(await beats(4), [1, 0, 0, 1], '错一次：15 秒后再试')
    assert.deepEqual(await beats(12), [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1], '再错：60 秒一次')
    mode = 'ok'
    assert.equal((await beats(12)).at(-1), 1)
    assert.deepEqual(await beats(2), [1, 1], '好了就回到 5 秒')
    wb.stopAssistants()
  } finally { delete globalThis.uni; delete globalThis.document }
})

test('存入知识库：存的是文件本身', async () => {
  const { wb, log } = saving()
  await wb.assistantFileAction(1, { action: 'save-vault', file: FILE })
  assert.deepEqual(log, [['vault', { id: 88, name: '回函.docx' }]])
})

test('看得见助理时每 5 秒重读清单（一次交办不到半分钟就跑完）；看不见、窗口不在前台时不读', async t => {
  t.mock.timers.enable({ apis: ['setInterval'] })
  globalThis.uni = { $on() {}, $off() {} }
  globalThis.document = { hidden: false }
  try {
    const wb = workbench({ leftPaneKey: 'files', assistantVisible: false })
    const beat = async () => { wb.calls.length = 0; t.mock.timers.tick(5000); await tick(); return wb.calls.length }
    wb.startAssistants(); await tick()
    assert.equal(await beat(), 0)
    wb.leftPaneKey = 'assistants'
    assert.equal(await beat(), 1)
    wb.sidebarCollapsed = true
    assert.equal(await beat(), 0)
    wb.assistantVisible = true
    assert.equal(await beat(), 1)
    document.hidden = true
    assert.equal(await beat(), 0)
    document.hidden = false
    wb.stopAssistants()
    assert.equal(await beat(), 0)
  } finally { delete globalThis.uni; delete globalThis.document }
})

test('恢复按钮写对话标题；没有标题时说「继续上次的对话」，不出内部编号', async () => {
  const page = read('pages/project-overview/project-overview.vue')
  const start = page.indexOf('    restartTaskLabel(task) {')
  const body = page.slice(start, page.indexOf('    recoverRestartTask(task) {', start))
  const methods = new Function('getAiConversations', `return {${body}}`)(async projectId => {
    if (projectId === 7) throw new Error('x')
    return [{ conversationId: 'conv-a9c4be6', title: ' 逐条看购销合同 ' }, { conversationId: 'b', title: '' }]
  })
  const wb = { restartTitles: {}, $t: (key, params) => key + (params ? ':' + params.name : ''), ...methods }
  const tasks = [{ conversationId: 'conv-a9c4be6', projectId: 900 }, { conversationId: 'b', projectId: 900 }, { conversationId: 'c', projectId: 7 }]
  await wb.loadRestartTitles(tasks)
  assert.deepEqual(tasks.map(task => wb.restartTaskLabel(task)), ['workbench.restartContinue:逐条看购销合同', 'workbench.restartContinueLast', 'workbench.restartContinueLast'])
  assert.match(page, /\{\{ restartTaskLabel\(task\) \}\}/)
})

// 把几份真实的方法组装成一个工作台：消息跳转、AI 菜单、恢复都走源码
const methodsOf = (path, name, deps) => new Function(...Object.keys(deps), read(path).replace(/^import .*$/gm, '').replace(`export const ${name} =`, 'return'))(...Object.values(deps))
const messageMethods = () => methodsOf('pages/project-overview/messageCenterTab.js', 'messageCenterTabMethods', { normalizeMessageTarget, messageCenterIdentity: () => 'one', ACCOUNT_CHANGED_EVENT: 'x' })
const menuMethods = pushed => methodsOf('pages/project-overview/menuCommands.js', 'menuCommandsMethods', { patchMenuState: state => pushed.push(state), isContextEligibleTab })

test('A2 分屏：任一边看得见助理就收起，与焦点在哪边无关；都不是了才恢复', () => {
  const tab = { tabType: 'assistant', assistantId: 1 }, doc = { id: 5, name: 'a.docx' }
  const visible = state => assistantTabComputed.assistantVisible.call({ splitMode: true, activeFileLeft: null, activeFileRight: null, ...state })
  for (const focusedPane of ['left', 'right']) {
    assert.equal(visible({ activeFileLeft: tab, activeFileRight: doc, focusedPane }), true)
    assert.equal(visible({ activeFileLeft: doc, activeFileRight: tab, focusedPane }), true)
    assert.equal(visible({ activeFileLeft: doc, activeFileRight: doc, focusedPane }), false)
  }
  assert.equal(visible({ splitMode: false, activeFileLeft: doc, activeFileRight: tab }), false, '没分屏时右边那条看不见')
  const page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /assistantVisible\(visible\) \{ this\.syncAiPanelForAssistant\(visible\) \}/)
  assert.doesNotMatch(page, /focusedAssistantId\(id, before\)/)
})

test('A13 右栏停着别的插件：不收、也不恢复；窄窗口收起的插件同样不动', () => {
  const wb = workbench({ rightPaneKey: 'plugin-voice' })
  wb.syncAiPanelForAssistant(true)
  assert.equal(wb.showAiPanel, true)
  const narrow = workbench({ rightPaneKey: 'plugin-voice', showAiPanel: false, panelAutoCollapsed: { tree: false, ai: true } })
  narrow.syncAiPanelForAssistant(true)
  assert.equal(narrow.panelAutoCollapsed.ai, true)
  narrow.syncAiPanelForAssistant(false)
  assert.equal(narrow.showAiPanel, false)
})

const cutTask = { conversationId: 'c-cut', projectId: 900, activeFileId: null }
function restart(wb, task = cutTask) {
  const went = []
  Object.assign(wb, { restartPendingTasks: [task], restartRecoveryFailed: false })
  const recovery = createRestartRecovery(wb, { pending: async () => [task], identity: () => 1, nextTick: async () => {}, fileDetail: async () => null, autoEligible: true, chatTimeoutMs: 60, navigate: async url => { went.push(url); return true } })
  return { recovery, went }
}

test('A1 重启前助理正在回答：清单还没读到也先读，打开那个助理并在它的对话里接着跑，不把隐藏工作区当案件', async () => {
  const wb = workbench({ projectId: null, hasProject: false })
  const { recovery, went } = restart(wb)
  const running = recovery.start()
  await tick(); await tick()
  const { conversation } = wb.leftFiles[0].assistantTarget
  assert.equal(wb.activeFileIdLeft, 'assistant:1')
  assert.equal(conversation.id, 'c-cut')
  assert.equal(conversation.resume.live(), true)
  conversation.resume.settle(true)
  assert.equal(await running, true)
  assert.deepEqual(went, [])
  assert.deepEqual(wb.restartPendingTasks, [])
  assert.equal(wb.restartRestoring, false)
})

test('A1 恢复条的「继续」走同一条路；没接上、助理已经删了、认不出是什么，都停下说没恢复，绝不跳过去', async () => {
  const cases = [
    { settle: false },
    { task: { ...cutTask, projectId: 999 } },
    { task: { ...cutTask, projectId: 999 }, api: { getProject: async () => { throw new Error('404') } } },
    { task: { ...cutTask, projectId: 999 }, api: { listAssistants: async () => { throw new Error('down') } } },
  ]
  for (const { settle, task, api } of cases) {
    const wb = workbench({ projectId: 3, api })
    const { recovery, went } = restart(wb, task)
    const running = recovery.recover(task || cutTask)
    await tick(); await tick()
    if (settle != null) wb.leftFiles[0].assistantTarget.conversation.resume.settle(settle)
    assert.equal(await running, false)
    assert.deepEqual(went, [])
    assert.equal(wb.restartRecoveryFailed, true)
    assert.equal(wb.restartPendingTasks.length, 1)
  }
  const matter = workbench({ projectId: null })
  const { recovery, went } = restart(matter, { ...cutTask, projectId: 42 })
  await recovery.recover({ ...cutTask, projectId: 42 })
  assert.deepEqual(went, ['/pages/project-overview/project-overview?id=42&restartConversation=c-cut'], '真正的案件照旧')
})

test('A3 消息跳转：清单没读到先读；指到助理的对话就打开那一段；隐藏工作区已经没有助理了就拒绝', async () => {
  const went = []
  const wb = workbench({ ...messageMethods(), leaveWorkbench: async url => { went.push(url); return true } })
  const target = projectId => ({ kind: 'agent', projectId, conversationId: '11111111-1111-4111-8111-111111111111' })
  assert.equal(await wb.openMessageTarget(target(901), 'local:1'), true)
  assert.equal(wb.activeFileIdLeft, 'assistant:2')
  assert.equal(wb.leftFiles[0].assistantTarget.conversation.id, target(901).conversationId)
  await assert.rejects(() => wb.openMessageTarget(target(999), 'local:2'), /targetUnavailable/)
  assert.deepEqual(went, [])
  await wb.openMessageTarget(target(42), 'local:3')
  assert.deepEqual(went, ['/pages/project-overview/project-overview?id=42&messageId=local%3A3'])
})

test('A3 总兜底：工作台带着隐藏工作区的 id 打开，换成无项目态并打开那个助理；助理没了就只回无项目态', async () => {
  const page = read('pages/project-overview/project-overview.vue')
  const start = page.indexOf('    async loadProjectInfo() {'), end = page.indexOf('\n    },\n', start)
  const visited = []
  const { loadProjectInfo } = new Function('getProject', 'recordProjectVisit', `return ({${page.slice(start, end)}\n}})`)(async id => ({ id, projectType: 'ASSISTANT' }), id => visited.push(id))
  const open = async (projectId, extra = {}) => {
    const went = []
    const wb = workbench({ projectId, loadProjectInfo, _deepLinkConversation: 'c1', leaveWorkbench: async url => { went.push(url); return true }, ...extra })
    await wb.loadProjectInfo(); await tick(); await tick()
    assert.equal(wb.project, undefined, '没有当成案件载入')
    return went
  }
  assert.deepEqual(await open(901), ['/pages/project-overview/project-overview?tab=assistant&assistantId=2&conversationId=c1'])
  assert.deepEqual(await open(999), ['/pages/project-overview/project-overview'])
  assert.deepEqual(visited, [], '不进最近项目')
  assert.match(page, /query\?\.tab === 'assistant'\) this\.openAssistantTab\(query\.assistantId \|\| null, \{ conversationId: query\.conversationId \|\| null \}\)/)
})

test('A8 AI 菜单：助理在焦点时停止、新对话、历史都是它的；没有的「问答 / 计划」此时灰掉', async () => {
  const pushed = [], did = []
  const own = { menuState: () => ({ aiRunning: true, aiMode: 'AGENT' }), startNewChat: () => did.push('own new'), menuStop: () => did.push('own stop'), menuSetMode: () => did.push('own mode') }
  const matter = { menuState: () => ({ aiRunning: false, aiMode: 'PLAN' }), startNewChat: () => did.push('matter new') }
  const wb = workbench({ ...menuMethods(pushed), activeLibreEditor: () => null, isPanelOpenIn: () => false, focusedAssistantId: 1, splitMode: true, focusedPane: 'right', toggleAiPanel: () => did.push('panel'),
    $refs: { chatInterface: matter, assistantRight: { chat: () => own, openChat: async () => own, openHistory: () => did.push('own history') } } })
  const flags = wb.buildMenuFlags()
  assert.equal(flags.aiRunning, true)
  assert.equal(flags.aiModeFixed, true)
  const on = (id, state) => isEnabled(COMMANDS.find(item => item.id === id), { page: 'workbench', flags: state })
  for (const id of ['ai.modeAsk', 'ai.modePlan', 'ai.modeAgent']) { assert.equal(on(id, flags), false, id); assert.equal(on(id, { ...flags, aiModeFixed: false }), true, id) }
  assert.equal(on('ai.stop', flags), true)
  const verbs = read('pages/project-overview/menuCommands.js')
  const run = verb => new Function('c', `return (async function () { switch ('${verb}') { ${verbs.match(new RegExp(`case '${verb}': .*`))[0]} } }).call(c)`)(wb)
  for (const verb of ['newChat', 'stopAi', 'openChatHistory']) await run(verb)
  assert.deepEqual(did, ['own new', 'own stop', 'own history'])
  wb.focusedAssistantId = null; did.length = 0
  await run('newChat')
  assert.deepEqual(did, ['matter new'])
  assert.equal(wb.buildMenuFlags().aiModePlan, true)
})

test('A14 写快照之前先把两边输入框里的字收到标签上', async () => {
  const tab = { id: 'assistant:1', tabType: 'assistant', assistantId: 1, name: 'A' }
  const wb = workbench({ ...tabSnapshotMethods, leftFiles: [tab], activeFileIdLeft: 'assistant:1', $refs: { assistantLeft: { keepDraft() { tab.assistantDraft = '刚打的字' } }, assistantRight: undefined } })
  assert.equal(wb.currentTabSnapshot().left[0].assistantDraft, '刚打的字')
})

test('B10 rail 短标签：20 个语种都有', () => {
  assert.match(read('pages/project-overview/railSort.js'), /assistants: 'workbench\.railLabelAssistants'/)
})

test('rail 与左栏：无项目态可用，排在项目概览之后；宿主按桌面端 / 客户视角过滤', () => {
  assert.equal(isPaneAllowedWithoutProject('assistants'), true)
  const rail = read('config/leftSidebarPlugins.js')
  const keys = [...rail.slice(rail.indexOf('export const LEFT_SIDEBAR_PLUGINS')).matchAll(/^    key: '([^']+)'/gm)].map(match => match[1])
  assert.equal(keys.indexOf('assistants'), keys.indexOf('home') + 1)
  const page = read('pages/project-overview/project-overview.vue')
  assert.match(page, /assistantsAvailable\(\) \{\s*return isDesktopHost\(\) && !this\.isClientView/)
  assert.equal(page.match(/p\.key !== 'assistants' \|\| this\.assistantsAvailable/g).length, 2, '有项目与无项目两条 rail 都过滤')
  for (const side of ['Left', 'Right']) assert.ok(page.includes(`<AssistantWorkspace v-else-if="activeFile${side}.tabType === 'assistant'" ref="assistant${side}" :key="activeFile${side}.id"`), side)
  assert.match(page, /query\?\.tab === 'assistant'/)
})

test('命令面板有「打开助理」', () => {
  const command = COMMANDS.find(item => item.id === 'go.assistant')
  assert.equal(command.label.zh, '打开助理')
  assert.match(read('pages/project-overview/menuCommands.js'), /case 'goAssistant': this\.openAssistantTab\(\)/)
})

test('头像：色调加一个字，缺省取名字首字，认不出的色调回到第一个', () => {
  assert.deepEqual(parseAvatar('sand:诉', '我的助理'), { tone: 'sand', glyph: '诉' })
  assert.deepEqual(parseAvatar('', '我的助理'), { tone: 'pine', glyph: '我' })
  assert.deepEqual(parseAvatar('neon:', 'legal'), { tone: 'pine', glyph: 'L' })
  assert.equal(formatAvatar({ tone: 'plum', glyph: '合同' }), 'plum:合')
  assert.equal(AVATAR_TONES.length, 5)
})

test('助理对话里自动命中的技能不留标签：没有技能入口，标签摘不掉也没处看说明', () => {
  assert.match(read('components/ChatInterface.vue'), /const skillChips = computed\(\(\) =>\n\s+skillDisabledByMode\.value \|\| props\.assistantMode \? \[\] :/)
})
