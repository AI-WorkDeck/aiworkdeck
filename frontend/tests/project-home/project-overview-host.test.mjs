// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览在工作台里的宿主接线与共享取数（dev-board#2641）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadApp } from './_overview-mount.mjs'

const PAGE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const APP = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')

function host(over = {}, env = {}) {
  const app = loadApp(env)
  const mod = app.load('pages/project-overview/projectOverviewPane.js')
  const vm = {
    projectId: 3, hasNamedProject: true, splitMode: false, leftFiles: [], isChatMode: false, chatCanvasVisible: false, tabsRestored: true,
    isClientView: false, currentUser: { id: 1, role: 'USER' }, canWriteProject: false, localProjectMembers: [], localProjectMembersLoaded: true, localProjectMembersProjectId: 3,
    permissionUserSettled: true, projectInfoLoaded: true, projectInfoFailed: false, projectMembersFailed: false, cloudMembersMerged: false, collabCloud: { linked: false }, projectClientCount: 0,
    $refs: {}, $t: (k) => k, calls: [], ...over,
  }
  for (const name of ['toggleLeftPane', 'openCalendarTab', 'toggleAiPanel', 'toggleHistoryDrawer']) vm[name] = (...a) => vm.calls.push([name, ...a])
  Object.assign(vm, mod.projectOverviewPaneMethods)
  for (const [k, fn] of Object.entries(mod.projectOverviewPaneComputed)) Object.defineProperty(vm, k, { get: () => fn.call(vm), configurable: true })
  return { vm, app, store: app.load('utils/projectOverviewStore.js') }
}

test('中栏什么时候是概览：命名项目、不分屏、没有标签；对话模式要画布展开；标签恢复完之前不画', () => {
  const at = (over) => { const { vm } = host(over); return [vm.overviewCenter, vm.showProjectNext] }
  assert.deepEqual(at({}), [true, true])
  assert.deepEqual(at({ tabsRestored: false }), [true, false], '先占位，不闪概览也不闪旧空态')
  assert.deepEqual(at({ leftFiles: [{ id: 1 }] }), [false, false])
  assert.deepEqual(at({ splitMode: true }), [false, false])
  assert.deepEqual(at({ hasNamedProject: false }), [false, false], '无项目态与散文件工作区保持原空态')
  assert.deepEqual(at({ isChatMode: true }), [false, false])
  assert.deepEqual(at({ isChatMode: true, chatCanvasVisible: true }), [true, true])
  assert.match(PAGE, /<view v-show="!showProjectNext \|\| isChatMode" class="tabs-bar">/, '对话模式保留标签栏里的「收起画布」；v-show 不拆滚轮监听')
})

test('身份：负责人立刻可用；其余等成员名单；读失败按只读放行，不让页面一直空着；客户成员识别得出来', () => {
  const ready = (over) => host(over).vm.overviewAccessReady
  assert.equal(ready({ canWriteProject: true, localProjectMembersLoaded: false }), true)
  assert.equal(ready({ localProjectMembersLoaded: false }), false)
  assert.equal(ready({ localProjectMembersLoaded: false, projectMembersFailed: true }), true)
  assert.equal(ready({ projectInfoLoaded: false, projectInfoFailed: true }), true)
  assert.equal(ready({ permissionUserSettled: false }), false)
  const client = (over) => host(over).vm.overviewIsClient
  assert.equal(client({}), false)
  assert.equal(client({ isClientView: true }), true)
  assert.equal(client({ localProjectMembers: [{ userId: 1, role: 'CLIENT_CONTACT' }] }), true)
  assert.equal(client({ localProjectMembers: [{ userId: 2, role: 'CLIENT' }] }), false)
})

test('hasClientMembers 的宿主取值：云端名单没并入、协作状态没读到、名单属于别的项目都是 null', () => {
  const has = (over) => host(over).vm.overviewHasClients
  assert.equal(has({}), false)
  assert.equal(has({ projectClientCount: 2 }), true)
  assert.equal(has({ collabCloud: null }), null)
  assert.equal(has({ collabCloud: { linked: true } }), null)
  assert.equal(has({ collabCloud: { linked: true }, cloudMembersMerged: true }), false)
  assert.equal(has({ localProjectMembersProjectId: 9 }), null)
  const load = PAGE.slice(PAGE.indexOf('    async loadProjectMembers() {'), PAGE.indexOf('    async onInviteMemberSuccess'))
  assert.ok(load.indexOf('this.cloudMembersMerged = false') < load.indexOf('getProjectMembers(projectId)'), '每次重读先回到「不知道」')
  assert.match(load, /this\.projectMembers = mergeMembers\(local, cloudMembers\)\s*this\.cloudMembersMerged = true/)
})

test('查看全部各落到既有入口；资源管理器已经开着时不会被收起', () => {
  const { vm } = host({ leftPaneKey: 'home', sidebarCollapsed: false, showAiPanel: false, showHistoryDrawer: false })
  vm.onOverviewViewAll('tasks'); vm.onOverviewViewAll('files'); vm.onOverviewViewAll('conversations')
  assert.deepEqual(vm.calls, [['openCalendarTab'], ['toggleLeftPane', 'files'], ['toggleAiPanel'], ['toggleHistoryDrawer']])
  const open = host({ leftPaneKey: 'files', sidebarCollapsed: false }).vm
  open.onOverviewViewAll('files')
  assert.deepEqual(open.calls, [])
})

test('文件清单变了：资源管理器刚拉过就直接用，不多发请求；它不在场才重取；客户身份什么都不做', async () => {
  const files = [{ id: 1, name: 'a.docx', updatedAt: '2026-12-01' }, { id: 2, name: 'staged.docx', parentId: 77, updatedAt: '2026-12-09' }]
  const tree = { showTree: true, viewMode: 'files', allFiles: files }
  const a = host({ $refs: { fileTree: tree } })
  a.vm.syncOverviewFiles({ projectId: 3 })
  assert.deepEqual(a.store.overviewPart(3, 'files').data.recent.map((f) => f.id), [1], '暂存区那一层已被滤掉，里面的文件不进最近文件')
  assert.deepEqual(a.app.calls, [])
  a.vm.syncOverviewFiles({ projectId: 4 })
  const b = host({}, { api: { getProjectFiles: async () => files } })
  b.vm.syncOverviewFiles({ projectId: 3 })
  assert.deepEqual(b.app.names(), ['getProjectFiles'])
  const c = host({ isClientView: true, $refs: { fileTree: tree } })
  c.vm.syncOverviewFiles({ projectId: 3 })
  assert.equal(c.store.overviewPart(3, 'files'), undefined)
})

test('导入：逐个走 import-local 到根目录，完成后刷新文件；全部失败不刷新', async () => {
  const run = async (api, over = {}) => {
    const { vm, app } = host({}, { api: { getProjectFiles: async () => [], ...api }, host: { fs: { showOpenDialog: async () => ({ canceled: false, filePaths: ['/a.pdf', '/b.pdf'], ...over }) } } })
    await vm.onOverviewChooseFiles()
    assert.equal(vm.projectImporting ?? false, false)
    return app
  }
  const ok = await run({ importLocalFile: async () => ({}) })
  assert.deepEqual(ok.calls.map((c) => c.slice(0, 4)), [['importLocalFile', 3, '/a.pdf', null], ['importLocalFile', 3, '/b.pdf', null], ['getProjectFiles', 3, null, true]])
  assert.deepEqual(ok.toasts, ['成功导入 2 个文件'])
  const bad = await run({ importLocalFile: async () => { throw new Error('x') } })
  assert.ok(!bad.names().includes('getProjectFiles'))
  assert.deepEqual(bad.toasts, ['文件导入失败，请重试'])
  const cancelled = await run({}, { canceled: true, filePaths: [] })
  assert.deepEqual([cancelled.calls, cancelled.toasts], [[], []])
  const web = host({}, {})
  await web.vm.onOverviewChooseFiles()
  assert.deepEqual(web.app.toasts, ['拖入导入仅桌面端支持'])
})

test('拖进投放区的文件夹归投放区，不会同时弹「打开为项目」', () => {
  assert.ok(APP.includes("t.closest('.file-tree, [data-awd-file-drop]')"))
})

test('共享取数：在途复用、短时间内不重取、force 重取；后发先至时旧响应作废，失败保留旧数据', async () => {
  const waits = []
  const { store, app } = host({}, { api: { getProjectProfile: () => new Promise((resolve, reject) => waits.push({ resolve, reject })) } })
  const reply = (v) => ({ data: { fields: [{ fieldKey: 'nextStep', fieldValue: v }] } })
  const a = store.loadOverviewPart(3, 'profile'), b = store.loadOverviewPart(3, 'profile', { force: true })
  assert.equal(waits.length, 1, '两块面板同时挂载只发一次')
  waits[0].resolve(reply('一')); await Promise.all([a, b])
  await store.loadOverviewPart(3, 'profile')
  assert.equal(waits.length, 1)
  const slow = store.loadOverviewPart(3, 'profile', { force: true })
  const fast = store.loadOverviewPart(3, 'profile', { restart: true })
  waits[2].resolve(reply('新')); await fast
  waits[1].resolve(reply('旧')); await slow
  assert.equal(store.profileField(3, 'nextStep'), '新')
  const failing = store.loadOverviewPart(3, 'profile', { force: true })
  waits[3].reject(new Error('net')); await failing
  assert.equal(store.profileField(3, 'nextStep'), '新')
  assert.ok(store.overviewPart(3, 'profile').error)
  assert.equal(app.calls.length, 4)
})
