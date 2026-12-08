// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// QA N13：对话框「+ → 添加文件」导入的文件要立刻出现在资源管理器，不必重开项目。
// ChatInterface 导入一轮后发 files-imported，工作台据此重载文件树。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')
const source = read('../../src/pages/project-overview/fileOpenTabs.js')
const body = source.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '')
  .replace('export const fileOpenTabsMethods = {', 'return {')
const methods = new Function('activityTracker', 'uni', body)({ trackActivePage() {} }, {})

function page(projectId, tree) {
  const vm = { projectId, $refs: { fileTree: tree } }
  vm.onChatFilesImported = methods.onChatFilesImported.bind(vm)
  return vm
}

test('导入完成后重载当前项目的文件树；别的项目的批次不动', () => {
  let loads = 0
  const vm = page(7, { loadFiles() { loads++ } })
  vm.onChatFilesImported({ projectId: 7 })
  vm.onChatFilesImported({ projectId: '7' })
  assert.equal(loads, 2)
  vm.onChatFilesImported({ projectId: 8 })
  assert.equal(loads, 2, '切走项目后旧批次的回报不能刷新新项目的树')
  page(7, undefined).onChatFilesImported({ projectId: 7 }) // 文件树没挂载（侧栏切到别的面板）也不报错
})

test('工作台在 ChatInterface 上绑定了 files-imported（发出的时机见 chat-external-drop.test.mjs 的 N13 用例）', () => {
  assert.match(read('../../src/pages/project-overview/project-overview.vue'), /@files-imported="onChatFilesImported"/)
})
