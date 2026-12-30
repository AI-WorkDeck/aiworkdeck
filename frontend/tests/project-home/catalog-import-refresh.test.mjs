// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2955：从账户目录取回文件到「当前项目」后，资源管理器要立刻重拉，不能等焦点刷新。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const welcome = readFileSync(new URL('../../src/components/welcome/WelcomePane.vue', import.meta.url), 'utf8')
function slice(source, start, end, deps = {}) {
  const from = source.indexOf(start)
  assert.ok(from >= 0, start)
  return new Function(...Object.keys(deps), `return {${source.slice(from, source.indexOf(end, from))}}`)(...Object.values(deps))
}
const storage = { setStorageSync() {} }
const hostMethods = slice(page, '    showCurrentProjectFiles(', '    switchToProject(p)', { uni: storage, workbenchStorageKey: () => 'k' })

test('取回到当前项目：欢迎页通知宿主重拉文件树', () => {
  const emitted = []
  const vm = { $emit: (...args) => emitted.push(args), isCurrent: p => p.id === 7,
    ...slice(welcome, '    onCatalogImported(', '    onCloudAccepted(') }
  vm.openProject = function (p) { if (this.isCurrent(p)) this.$emit('activate-current-project') }
  vm.onCatalogImported({ projectId: 7 })
  assert.deepEqual(emitted, [['activate-current-project', { refreshFiles: true }]])
})

test('宿主收到 refreshFiles：资源管理器重拉，普通激活不重拉', async () => {
  let loads = 0
  const vm = { hasNamedProject: true, isClientView: false, projectId: 7,
    $refs: { fileTree: { loadFiles: async () => { loads++ } } }, ...hostMethods }
  vm.showCurrentProjectFiles()
  assert.equal(loads, 0)
  vm.showCurrentProjectFiles({ refreshFiles: true })
  assert.equal(loads, 1)
  assert.equal(vm.leftPaneKey, 'files')
})
