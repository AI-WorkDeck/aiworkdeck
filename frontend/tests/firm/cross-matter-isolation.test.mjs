// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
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

test('事项 735 预留接口：AiAccountSwitch 暴露按对话选择/切换自有 AI 账号的干净契约', () => {
  const src = readFileSync(new URL('../../src/components/firm/AiAccountSwitch.vue', import.meta.url), 'utf8')
  assert.match(src, /\bconversationId\s*:/)
  assert.match(src, /\bselectedProvider\s*:/)
  assert.match(src, /\bonPick\s*:/)
  assert.match(src, /emits:\s*\[[^\]]*'select'/)

  const chatSrc = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chatSrc, /<AiAccountSwitch[^>]*:conversation-id="currentConversationId"/)
})
