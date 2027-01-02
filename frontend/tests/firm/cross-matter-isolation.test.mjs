// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createConversationOwnAiStore } from '../../src/utils/conversationOwnAi.js'
import {
  isMatterTab,
  matterKey,
  paneForFile,
  canWriteMatter,
  matterFront,
  createMatterScope,
} from '../../src/pages/project-overview/matterScope.js'

function loadFirmMatterFiles(api = {}) {
  const source = readFileSync(new URL('../../src/pages/project-overview/firmMatterFiles.js', import.meta.url), 'utf8')
  const deps = { canWriteMatter, createMatterScope, isMatterTab, matterFront, matterKey, paneForFile, ...api }
  const fn = new Function(
    ...Object.keys(deps),
    source.replace(/^import .*$/gm, '').replaceAll('export const', 'const') +
      '\nreturn { firmMatterFilesData, firmMatterFilesComputed, firmMatterFilesMethods }',
  )
  return fn(...Object.values(deps))
}

test('跨案件并排：案件 A / B / C 的文件、编辑器与上下文严格隔离，不互串', () => {
  const tabA = { id: 101, name: 'A-股权转让协议.docx' } // 主案件（项目 10）
  const tabB = { id: 201, name: 'B-建设工程合同.docx', workspaceProjectId: '20', matterName: '建工纠纷案' }
  const tabC = { id: 301, name: 'C-保密协议.docx', workspaceProjectId: '30', matterName: '并购保密案' }
  const assistantTab = { id: 401, name: '助理备忘.docx', workspaceProjectId: '999' } // 助理文件，无 matterName

  assert.equal(isMatterTab(tabA), false)
  assert.equal(isMatterTab(tabB), true)
  assert.equal(isMatterTab(tabC), true)
  assert.equal(isMatterTab(assistantTab), false)
  assert.equal(matterKey(assistantTab), '')
  assert.equal(matterKey(tabB), '20')
  assert.equal(matterKey(tabC), '30')

  const execA = { tag: 'exec-A' }
  const execB = { tag: 'exec-B' }
  const execC = { tag: 'exec-C' }
  const opened = []

  const page = {
    projectId: '10',
    isClientView: false,
    canWriteProject: true,
    focusedPane: 'left',
    leftFiles: [tabA, assistantTab],
    rightFiles: [tabB, tabC],
    activeFileLeft: tabA,
    activeFileRight: tabB,
    firmMatterAccess: { 20: true, 30: false },
    firmPanes: [
      { conversationId: 'conv-B', matter: { id: '20', name: '建工纠纷案' } },
      { conversationId: 'conv-C', matter: { id: '30', name: '并购保密案' } },
    ],
    useLibreEditor: () => true,
    getLibreExecutorMap: () => ({ 'left:101': execA, 'right:201': execB, 'right:301': execC }),
    firmPaneOf: id => page.firmPanes.find(p => p.conversationId === id) || null,
    firmPaneChat: pane => (pane ? { id: `chat:${pane.conversationId}` } : null),
    openFile: (file, opts) => opened.push({ file, opts }),
    openMatterFile: () => {},
    libreBootingInstances: id => [`boot:${id}`],
  }

  const scopeB = createMatterScope(page, { id: '20', name: '建工纠纷案' }, {})
  const scopeC = createMatterScope(page, { id: '30', name: '并购保密案' }, {})

  // 1. 文件与活跃标签隔离
  assert.deepEqual(scopeB.leftFiles, [])
  assert.deepEqual(scopeB.rightFiles.map(t => t.id), [201])
  assert.equal(scopeB.activeFileIdLeft, null)
  assert.equal(scopeB.activeFileIdRight, 201)
  assert.equal(scopeB.libreOfficeExecutor, execB)
  assert.equal(scopeB.canWriteProject, true)

  // 案件 C 的文件当前未在眼前（right 显示的是 tabB），所以 C 拿不到 B 的编辑器，也无写权限
  assert.deepEqual(scopeC.rightFiles.map(t => t.id), [301])
  assert.equal(scopeC.activeFileIdRight, null)
  assert.equal(scopeC.libreOfficeExecutor, null)
  assert.equal(scopeC.libreOfficeActive, false)
  assert.equal(scopeC.canWriteProject, false)

  // 2. AI 打开文件：强制带本案 workspaceProjectId + matterName + quiet:true，不抢主案件焦点
  scopeB.openFile({ id: 202, name: 'B-补充协议.docx' })
  assert.equal(opened.length, 1)
  assert.equal(opened[0].file.workspaceProjectId, '20')
  assert.equal(opened[0].file.matterName, '建工纠纷案')
  assert.equal(opened[0].opts.quiet, true)

  // 3. 分屏排布：主案件在左时，跨案件文件开在右侧，绝不覆盖主案件
  assert.equal(paneForFile({ splitMode: false, focusedPane: 'left', left: tabA, right: null }, tabB), 'right')
  assert.equal(paneForFile({ splitMode: true, focusedPane: 'left', left: tabA, right: tabB }, tabB), 'right')
  assert.equal(paneForFile({ splitMode: true, focusedPane: 'right', left: tabA, right: tabB }, tabA), 'left')

  // 4. 私有记账字段（_开头）互不污染
  scopeB._activeStreamDoc = 'B-201'
  scopeC._activeStreamDoc = 'C-301'
  assert.equal(page._activeStreamDoc, undefined)
  assert.equal(scopeB._activeStreamDoc, 'B-201')
  assert.equal(scopeC._activeStreamDoc, 'C-301')
})

test('跨案件并排：AI 上下文（当前文档与选区）按案件严格隔离，无对应对话时拒绝跨案发送', async () => {
  const { firmMatterFilesComputed, firmMatterFilesMethods } = loadFirmMatterFiles()
  const tabA = { id: 101, name: 'A-主案合同.docx' }
  const tabB = { id: 201, name: 'B-并排合同.docx', workspaceProjectId: '20', matterName: '案件B' }
  const tabC = { id: 301, name: 'C-只读合同.docx', workspaceProjectId: '30', matterName: '案件C' }

  const toasts = []
  globalThis.uni = { showToast: payload => toasts.push(payload) }
  try {
    const sent = []
    const page = {
      ...firmMatterFilesMethods,
      focusedPane: 'left',
      leftFiles: [tabA],
      rightFiles: [tabB, tabC],
      activeFileLeft: tabA,
      activeFileRight: tabB,
      firmSelections: { 101: '主案机密条款', 201: '案件B违约条款', 301: '案件C保密条款' },
      firmPanes: [
        { conversationId: 'conv-B', matter: { id: '20', name: '案件B' } },
      ],
      firmFrontPane: null,
      firmPaneChat: pane => (pane ? {
        sendExternalPrompt: (prompt, opts) => sent.push({ conv: pane.conversationId, prompt, opts }),
      } : null),
      $t: (key, params) => `${key}:${params?.name || ''}`,
    }

    const tabs = firmMatterFilesComputed.firmMatterTabs.call(page)
    page.firmMatterTabs = tabs
    assert.deepEqual(Object.keys(tabs), ['20'])
    assert.equal(tabs['20'].id, 201)
    assert.equal(tabs['20'].workspaceProjectId, undefined)
    assert.equal(tabs['20'].matterName, undefined)

    const selections = firmMatterFilesComputed.firmMatterSelections.call(page)
    assert.deepEqual(selections, { 20: { fileId: 201, text: '案件B违约条款' } })
    assert.equal(selections['10'], undefined)
    assert.equal(selections['30'], undefined)

    // 案件 B 的选区只发给案件 B 的对话
    await page.sendMatterPrompt(tabB, { prompt: '审查违约金', selectionText: '案件B违约条款' })
    assert.equal(sent.length, 1)
    assert.equal(sent[0].conv, 'conv-B')
    assert.equal(sent[0].opts.fileId, 201)

    // 案件 C 没有打开并排对话时，绝不串发给案件 B 或主案，而是提示用户先打开案件 C 对话
    await page.sendMatterPrompt(tabC, { prompt: '审查保密条款', selectionText: '案件C保密条款' })
    assert.equal(sent.length, 1)
    assert.equal(toasts.length, 1)
    assert.match(toasts[0].title, /workbench\.firm\.openMatterChat:案件C/)
  } finally {
    delete globalThis.uni
  }
})

test('事项 735 + 920 端到端接线：AiAccountSwitch 按对话持久化切换且跨案件副栏严格隔离', async () => {
  const src = readFileSync(new URL('../../src/components/firm/AiAccountSwitch.vue', import.meta.url), 'utf8')
  assert.match(src, /\bconversationId\s*:/)
  assert.match(src, /\bselectedProvider\s*:/)
  assert.match(src, /\bselectedProblem\s*:/)
  assert.match(src, /\bonPick\s*:/)
  assert.match(src, /emits:\s*\[[^\]]*'select'/)

  const chatSrc = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chatSrc, /<AiAccountSwitch[^>]*:conversation-id="currentConversationId"/)
  assert.match(chatSrc, /:selected-provider="conversationSelectedProvider"/)
  assert.match(chatSrc, /:on-pick="pickConversationAiAccount"/)
  assert.match(chatSrc, /ownAccountProvider\s*:/)

  // 运行时隔离：主栏案件 A（conv-A）、同案对话 B（conv-B）与并排副栏案件 C（conv-C）互不串台
  const serverDb = new Map([
    ['conv-A', { conversationId: 'conv-A', bound: true, provider: 'deepseek', effectiveProvider: 'deepseek', inherited: false, problem: null }],
    ['conv-B', { conversationId: 'conv-B', bound: true, provider: null, effectiveProvider: null, inherited: false, problem: null }],
    ['conv-C', { conversationId: 'conv-C', bound: true, provider: 'claude-plan', effectiveProvider: 'claude-plan', inherited: false, problem: 'signed_out' }],
  ])
  const store = createConversationOwnAiStore({
    getBinding: async id => serverDb.get(id) || { conversationId: id, bound: false, provider: null, effectiveProvider: null, inherited: true, problem: null },
    setBinding: async (id, provider) => {
      const next = { conversationId: id, bound: true, provider: provider || null, effectiveProvider: provider || null, inherited: false, problem: null }
      serverDb.set(id, next)
      return next
    },
  })

  await Promise.all([store.load('conv-A'), store.load('conv-B'), store.load('conv-C')])
  assert.equal(store.overrideOf('conv-A'), 'deepseek')
  assert.equal(store.overrideOf('conv-B'), 'official')
  assert.equal(store.overrideOf('conv-C'), 'claude-plan')
  assert.equal(store.problemOf('conv-C'), 'signed_out')

  // 切换 conv-A 为 claude，绝不影响同案 conv-B 或并排副栏案件 conv-C
  await store.pick('conv-A', 'claude')
  assert.equal(store.overrideOf('conv-A'), 'claude')
  assert.equal(store.overrideOf('conv-B'), 'official')
  assert.equal(store.overrideOf('conv-C'), 'claude-plan')
  assert.equal(store.problemOf('conv-C'), 'signed_out')

  // 新建对话先选账户再落库（seed）
  store.seed('conv-new-1', 'deepseek')
  assert.equal(store.overrideOf('conv-new-1'), 'deepseek')
})

test('跨案件防泄密（B2）：handleAiDrop 严拒副栏案件 B 生成文件卡片或标签拖入主栏案件 A', () => {
  const src = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const start = src.indexOf('    handleAiDrop(e, target) {')
  const end = src.indexOf('    /** 把一份项目文件挂进 AI 上下文', start)
  assert.ok(start > 0 && end > start, '应能定位 handleAiDrop 方法')
  const body = src.slice(start, end)
  const fn = new Function(
    'nativeDataTransfer',
    'consumePluginImDrag',
    'isContextEligibleTab',
    'captureDroppedFiles',
    'isExternalFileDrag',
    'host',
    'errorText',
    `return { ${body} }.handleAiDrop`,
  )
  const handleAiDrop = fn(
    e => e?.dataTransfer || null,
    () => ({ handled: false }),
    () => true,
    () => [],
    () => false,
    { fs: {} },
    e => String(e),
  )

  const added = []
  const toasts = []
  globalThis.uni = { showToast: payload => toasts.push(payload) }
  try {
    const page = {
      projectId: '10',
      projectName: '主案件A',
      dragOverAiPanel: true,
      draggingRailKey: null,
      draggingPanelKey: null,
      draggingTab: null,
      $refs: { chatInterface: { id: 'chat-A' } },
      $t: (key, params) => `${key}:${params?.name || ''}`,
      finishInternalFileDragOnAiDrop() {},
      onTabDragEnd() { this.draggingTab = null },
      findOpenTab: id => ({ id, name: 'B保密.docx', workspaceProjectId: '20', matterName: '案件B' }),
      addDraggedFileToAiContext: file => added.push(file),
    }

    // 1. 从副栏案件 B 拖入生成的文件卡片（projectId=20）→ 必须拦截
    handleAiDrop.call(page, {
      preventDefault() {},
      dataTransfer: {
        getData: type => type === 'application/x-checkba-file'
          ? JSON.stringify({ fileId: 205, projectId: 20, name: '案件B保密备忘录.docx', source: 'chat-generated' })
          : '',
      },
    })
    assert.equal(added.length, 0)
    assert.equal(toasts.length, 1)
    assert.match(toasts[0].title, /workbench\.firm\.dropOtherMatter:主案件A/)

    // 2. 拖入案件 B 已打开的文件标签 → 必须拦截
    page.draggingTab = { fileId: 205 }
    handleAiDrop.call(page, { preventDefault() {} })
    assert.equal(added.length, 0)
    assert.equal(toasts.length, 2)

    // 3. 拖入本案 A 的文件（projectId=10）→ 正常放行
    handleAiDrop.call(page, {
      preventDefault() {},
      dataTransfer: {
        getData: type => type === 'application/x-checkba-file'
          ? JSON.stringify({ fileId: 101, projectId: 10, name: '案件A合同.docx' })
          : '',
      },
    })
    assert.equal(added.length, 1)
    assert.equal(added[0].id, 101)
  } finally {
    delete globalThis.uni
  }
})

test('跨案件副栏宿主能力隔离（B3）：openFileCheckTab 带 matter 隔离，openWorkflowEditorTab 与 openTabularCell 严禁串改主案', () => {
  const paneSfc = readFileSync(new URL('../../src/components/firm/FirmChatPane.vue', import.meta.url), 'utf8')
  const paneScript = paneSfc.slice(paneSfc.indexOf('<script>') + 8, paneSfc.lastIndexOf('</script>'))
    .replace(/^import .*$/gm, '')
    .replace('export default', 'return')
  const paneDef = new Function(
    'ChatInterface', 'FirmChatTabs', 'AwdLoadingBlock', 'getAiHistory', 'withinOpeningLimit', 'putDraftBack',
    paneScript,
  )()

  const hostCalls = []
  const toasts = []
  globalThis.uni = { showToast: payload => toasts.push(payload) }
  try {
    const crossVm = {
      projectId: '20',
      matter: { id: '20', name: '案件B' },
      otherMatter: '案件B',
      hostOpenFileCheckTab: (table, matter) => hostCalls.push(['fileCheck', table, matter]),
      hostOpenWorkflowEditorTab: req => hostCalls.push(['workflow', req]),
      hostOpenTabularCell: payload => hostCalls.push(['tabular', payload]),
      $t: (key, params) => `${key}:${params?.name || ''}`,
    }
    const provided = paneDef.provide.call(crossVm)
    provided.openFileCheckTab({ hits: [] })
    provided.openWorkflowEditorTab({ focusSection: 'contract_review' })
    provided.openTabularCell({ tableId: 't1', fileId: '205', colId: 'c1' })

    assert.deepEqual(hostCalls, [['fileCheck', { hits: [] }, { id: '20', name: '案件B' }]])
    assert.equal(toasts.length, 2)
    assert.match(toasts[0].title, /workbench\.firm\.openMatterFirst:案件B/)
    assert.match(toasts[1].title, /workbench\.firm\.openMatterFirst:案件B/)

    // 同案副栏（otherMatter 为空）照常透传
    const sameVm = { ...crossVm, matter: null, otherMatter: '' }
    const sameProvided = paneDef.provide.call(sameVm)
    sameProvided.openWorkflowEditorTab({ focusSection: 'contract_review' })
    sameProvided.openTabularCell({ tableId: 't1', fileId: '101', colId: 'c1' })
    assert.equal(hostCalls.length, 3)
  } finally {
    delete globalThis.uni
  }

  // fileCheckTabMethods 对跨案件核查表独立建 id、带 matterName 与 workspaceProjectId、不覆盖主案左屏
  const checkSrc = readFileSync(new URL('../../src/pages/project-overview/fileCheckTab.js', import.meta.url), 'utf8')
  const { fileCheckTabMethods } = new Function(
    'fileCheckTabId',
    checkSrc.replace(/^import .*$/gm, '').replace('export const', 'const') + '\nreturn { fileCheckTabMethods }',
  )(() => 'fc-1')
  const page = {
    leftFiles: [{ id: 101, name: '主案合同.docx' }],
    rightFiles: [],
    activeFileIdLeft: 101,
    activeFileIdRight: null,
    splitMode: false,
    focusedPane: 'left',
    isChatMode: true,
    chatCanvasOpen: false,
    $t: () => '文件核查表',
    $nextTick: () => {},
    triggerWorkbenchResize: () => {},
    filePane: tab => paneForFile({ splitMode: false, focusedPane: 'left', left: { id: 101 }, right: null }, tab),
  }
  fileCheckTabMethods.openFileCheckTab.call(page, { hits: [{ fileId: 205, name: '补充协议.docx' }] }, { id: '20', name: '案件B' })
  assert.equal(page.leftFiles.length, 1)
  assert.equal(page.rightFiles.length, 1)
  assert.equal(page.rightFiles[0].id, 'fc-1:20')
  assert.equal(page.rightFiles[0].workspaceProjectId, '20')
  assert.equal(page.rightFiles[0].matterName, '案件B')
  assert.deepEqual(page.rightFiles[0].matter, { id: '20', name: '案件B' })
  assert.equal(page.chatCanvasOpen, true)

  // FileCheckGrid 模板按 tab.matter 路由到 openMatterFile
  const hostSrc = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(hostSrc, /activeFileLeft\.matter \? openMatterFile\(activeFileLeft\.matter/)
  assert.match(hostSrc, /activeFileRight\.matter \? openMatterFile\(activeFileRight\.matter/)
})

