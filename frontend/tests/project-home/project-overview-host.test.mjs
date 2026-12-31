// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览在工作台里的宿主接线与共享取数（dev-board#2641）。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { afterEach } from 'node:test'
import { cleanup, loadApp, mount, settle } from './_overview-mount.mjs'

const PAGE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const APP = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')

afterEach(cleanup)

function host(over = {}, env = {}) {
  const app = loadApp(env)
  const mod = app.load('pages/project-overview/projectOverviewPane.js')
  const vm = {
    projectId: 3, hasNamedProject: true, splitMode: false, leftFiles: [], isChatMode: false, chatCanvasVisible: false, tabsRestored: true,
    overviewReady: true, permissionUserFailed: false, overviewIdentityLate: false, isClientView: false, currentUser: { id: 1, role: 'USER' }, permissionUserLoaded: true, leftPaneKey: 'files', sidebarCollapsed: false, localMode: false, overviewRemembered: null, canWriteProject: false, localProjectMembers: [], localProjectMembersLoaded: true, localProjectMembersProjectId: 3,
    permissionUserSettled: true, projectInfoLoaded: true, projectInfoFailed: false, projectMembersFailed: false, collabCloud: { linked: false }, projectClientCount: 0,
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
  assert.match(PAGE, /<view v-show="!overviewHidesTabs && !\(firmFilesShown && !chatHasCanvasTabs\)" class="tabs-bar">/, 'v-show 不拆滚轮监听')
  const hides = (over) => host(over).vm.overviewHidesTabs
  assert.equal(hides({}), true)
  assert.equal(hides({ isChatMode: true, chatCanvasVisible: true }), false, '对话模式保留标签栏里的「收起画布」')
  assert.equal(hides({ leftFiles: [{ id: 1 }] }), false)
  assert.equal(hides({ overviewReady: false }), false, '主列还没有可见内容：标签栏先留着')
  // 客户：安静首屏、自己打开左栏概览后的客户版概览，标签栏与「＋」都照改版前在
  for (const leftPaneKey of ['dd-files', 'home']) {
    assert.equal(hides({ isClientView: true, leftPaneKey }), false)
    assert.equal(hides({ localProjectMembers: [{ userId: 1, role: 'CLIENT' }], leftPaneKey }), false)
  }
  assert.equal(hides({ localProjectMembersLoaded: false }), false, '还不知道是不是客户时先留着')
})

test('身份：负责人立刻可用；其余等成员名单；读失败按客户处理；客户成员识别得出来', () => {
  const ready = (over) => host(over).vm.overviewAccessReady
  assert.equal(ready({ canWriteProject: true, localProjectMembersLoaded: false }), true)
  assert.equal(ready({ localProjectMembersLoaded: false }), false)
  assert.equal(ready({ localProjectMembersLoaded: false, projectMembersFailed: true }), true)
  assert.equal(ready({ projectInfoLoaded: false, projectInfoFailed: true }), true)
  assert.equal(ready({ permissionUserLoaded: false, permissionUserSettled: false }), false, '还在读')
  for (const over of [{ permissionUserFailed: true }, { permissionUserSettled: false, overviewIdentityLate: true }]) {
    const { vm } = host({ permissionUserLoaded: false, overviewRemembered: { userId: 1, canEdit: true }, ...over })
    assert.deepEqual([vm.overviewAudience, vm.overviewProvisional, vm.overviewHidesTabs, vm.overviewUserId], ['client', false, false, 1], '读不到当前用户、或等太久：按客户处理，不停在「未知」')
  }
  assert.equal(host({ localProjectMembersLoaded: false, projectMembersFailed: true }).vm.overviewIsClient, true)
  assert.equal(host({ localProjectMembersLoaded: false }).vm.overviewCanEdit, false, '身份未知时不给写按钮')
  const client = (over) => host(over).vm.overviewIsClient
  assert.equal(client({}), false)
  assert.equal(client({ isClientView: true }), true)
  assert.equal(client({ localProjectMembers: [{ userId: 1, role: 'CLIENT_CONTACT' }] }), true)
  assert.equal(client({ localProjectMembers: [{ userId: 2, role: 'CLIENT' }] }), false)
})

test('查看全部各落到既有入口；资源管理器已经开着时不会被收起', () => {
  const { vm } = host({ leftPaneKey: 'home', sidebarCollapsed: false, showAiPanel: false, showHistoryDrawer: false })
  vm.onOverviewViewAll('files'); vm.onOverviewViewAll('conversations')
  assert.deepEqual(vm.calls, [['toggleLeftPane', 'files'], ['toggleAiPanel'], ['toggleHistoryDrawer']])
  const open = host({ leftPaneKey: 'files', sidebarCollapsed: false }).vm
  open.onOverviewViewAll('files')
  assert.deepEqual(open.calls, [])
})

test('文件清单变了：资源管理器刚拉过就直接用，不多发请求；它不在场才重取；客户身份什么都不做', async () => {
  const files = [{ id: 1, name: 'a.docx', updatedAt: '2026-12-01' }, { id: 2, name: 'staged.docx', parentId: 77, updatedAt: '2026-12-09' }]
  const tree = { showTree: true, viewMode: 'files', projectId: 3, fileLoadRequest: 1, _treeLoadedBy: 1, allFiles: files }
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

test('一次几份、只进来一部分：提示点名没进来的是哪几份、为什么；太多就列前三份加总数', async () => {
  const { t } = await import('./_overview-mount.mjs')
  const same = (path) => new Error('该文件夹下已存在同名文件: ' + path.split(/[\\/]/).pop())
  const run = async (names, bad, how) => {
    const paths = names.map((n) => (n.startsWith('C:') ? n : '/证据/' + n))
    const { vm, app } = host({}, {
      api: { getProjectFiles: async () => [], importLocalFile: async (pid, path) => { if (bad.some((b) => path.endsWith(b))) throw same(path); return {} } },
      host: { fs: { showOpenDialog: async () => ({ canceled: false, filePaths: paths }), getPathForFile: (f) => '/证据/' + f.name } },
      fake: { 'utils/errorToast.js': { errorText: (e) => e.message } },
    })
    if (how === '拖入') await vm.onOverviewImportFiles(names.map((n) => new window.File(['x'], n)))
    else await vm.onOverviewChooseFiles()
    assert.equal(app.toasts.length, 1)
    return app.toasts[0].split('\n')
  }
  for (const how of ['拖入', '选择']) {
    assert.deepEqual(await run(['a.pdf', '合同.docx', 'b.pdf'], ['合同.docx'], how), ['成功 2 个，失败 1 个', '合同.docx：该文件夹下已存在同名文件: 合同.docx'], how)
    const many = await run(['a.pdf', '1.docx', '2.docx', '3.docx', '4.docx', '5.docx'], ['.docx'], how)
    assert.deepEqual(many.map((l) => l.split('：')[0]), ['成功 1 个，失败 5 个', '1.docx', '2.docx', '3.docx', '等 5 个没有导入'], how)
  }
  assert.equal((await run(['a.pdf', 'C:\\证据\\合同.docx'], ['合同.docx'], '选择'))[1].split('：')[0], '合同.docx', 'Windows 路径只留文件名')
  // 20 种语言占位符齐全
  const { readdirSync } = await import('node:fs')
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir).filter((d) => /^[a-z]{2}-[A-Z]{2}$/.test(d))
  assert.equal(locales.length, 20)
  for (const loc of locales) {
    const f = (await import(new URL(loc + '/fileTree.js', dir).href)).default
    assert.ok(f.importFailedItem.includes('{name}') && f.importFailedItem.includes('{reason}') && f.importFailedMore.includes('{count}'), loc)
  }
  assert.ok(t('fileTree.importFailedMore', { count: 5 }).includes('5'))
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

test('右侧正列着「近期对话」才让主列收起那一组；在某个对话里、面板关着、停在别的面板、没有对话可列都不收', () => {
  const hide = (over) => host({ showAiPanel: true, rightPaneKey: 'ai', currentConversationId: null, chatHistoryList: [{ id: 'c' }], loadingHistory: false, ...over }).vm.overviewHideConversations
  assert.equal(hide({}), true)
  assert.equal(hide({ currentConversationId: 'c' }), false)
  assert.equal(hide({ showAiPanel: false }), false)
  assert.equal(hide({ rightPaneKey: 'plugin-insight' }), false)
  assert.equal(hide({ chatHistoryList: [] }), false)
  assert.equal(hide({ chatHistoryList: [], loadingHistory: true }), true, '清单还在取：不让主列闪一下又收走')
  assert.equal(hide({ showAiPanel: false, isChatMode: true }), true)
  assert.equal((PAGE.match(/:hide-conversations="overviewHideConversations"/g) || []).length, 1)
  // 判据与 ChatInterface 自己那一段一致：新对话空态 + 有近期对话
  const chat = readFileSync(new URL('../../src/components/ChatInterface.vue', import.meta.url), 'utf8')
  assert.match(chat, /v-if="bubbles\.length === 0 && !isStreaming" class="empty-flow-container"/)
  assert.match(chat, /v-if="recentHistory && recentHistory\.length > 0" class="empty-bottom-section"/)
  assert.match(chat, /emit\('conversation-changed', id \|\| null\), \{ immediate: true \}/)
})

test('一次打开只发一次整树请求：资源管理器在场时概览等它那一次；它失败、不在场或在回收站才自己取', async () => {
  const files = [{ id: 1, name: 'a.docx', updatedAt: '2026-12-01' }]
  const world = (tree) => {
    const h = host({ $refs: tree ? { fileTree: tree } : {} }, { api: { getProjectFiles: async () => files } })
    h.vm.registerOverviewTree()
    return h
  }
  let done
  const tree = { showTree: true, viewMode: 'files', projectId: 3, fileLoadRequest: 1, allFiles: [], loadError: null, _fileLoadPromise: new Promise((r) => { done = r }) }
  const a = world(tree)
  const loading = a.store.loadOverviewPart(3, 'files')
  // 等的过程中资源管理器又重拉了一次：以新的那次为准
  let done2
  tree._fileLoadPromise = new Promise((r) => { done2 = r })
  done()
  await new Promise((r) => setImmediate(r))
  assert.equal(a.store.overviewPart(3, 'files'), undefined)
  tree.allFiles = files; tree._treeLoadedBy = 1; done2()
  await loading
  assert.deepEqual(a.store.overviewPart(3, 'files').data.recent.map((f) => f.id), [1])
  assert.deepEqual(a.app.calls, [], '概览自己没有发请求')

  for (const other of [null, { ...tree, fileLoadRequest: 2 }, { ...tree, viewMode: 'recycle' }]) {
    const b = world(other)
    await b.store.loadOverviewPart(3, 'files')
    assert.deepEqual(b.app.names(), ['getProjectFiles'])
  }
  a.vm.unregisterOverviewTree()
  await a.store.loadOverviewPart(3, 'files', { force: true })
  assert.deepEqual(a.app.names(), ['getProjectFiles'], '工作台卸载后不再指着它')
  // 别的项目不借用这棵树
  const c = world(tree)
  await c.store.loadOverviewPart(9, 'files')
  assert.deepEqual(c.app.names(), ['getProjectFiles'])
  assert.match(PAGE, /onLoad\(query\) \{[\s\S]{0,160}this\.registerOverviewTree\?\.\(\)/)
  assert.match(PAGE, /beforeUnmount\(\) \{[\s\S]{0,1200}this\.unregisterOverviewTree\?\.\(\)/)
})

test('当日摘要：每天一次、写明全部项目，显示在状态栏而不是盖住主角的 toast；5 秒后收起', async (ctx) => {
  const h = host({}, { api: { getCalendarSummary: async () => ({ data: { overdue: 2, today: 1 } }) } })
  window.localStorage.removeItem('awd_task_digest_date')
  const { todayDigest } = h.app.load('utils/taskReminders.js')
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  assert.deepEqual(await todayDigest({ show: (text) => h.vm.showDailyDigest(text) }), { overdue: 2, today: 1 })
  assert.equal(h.vm.dailyDigest, '全部项目：今天有 1 件事项，2 件已逾期')
  assert.deepEqual(h.app.toasts, [])
  ctx.mock.timers.tick(5000)
  assert.equal(h.vm.dailyDigest, '')
  await todayDigest({ show: (text) => h.vm.showDailyDigest(text) })
  assert.equal(h.vm.dailyDigest, '', '当天第二次不再出现')
  ctx.mock.timers.reset()
  assert.match(PAGE, /<view class="status-bar" v-if="!isClientView">[\s\S]*?v-if="dailyDigest" class="status-item status-digest" role="status"[\s\S]*?class="status-spacer"/)
  assert.match(PAGE, /if \(!this\.isClientView\) todayDigest\(\{ show: \(text\) => this\.showDailyDigest\(text\) \}\)/)
})

test('300 个文件的树：概览只在缓存里留一份不做响应式的小摘要；整棵树只扫一遍，读的是原始数据；资源管理器那次响应不再扫第二遍', async () => {
  const { Vue } = await import('./_overview-mount.mjs')
  const make = (n) => {
    let reads = 0
    const raw = Array.from({ length: n }, (_, i) => {
      const f = { id: i + 1, fileType: 'docx', parentId: null, updatedAt: new Date(2026, 0, 1, 0, i).toISOString() }
      Object.defineProperty(f, 'name', { enumerable: true, get() { reads++; return `f${i}.docx` } })
      return f
    })
    // 资源管理器组件 data() 里的那份：深层响应式。隔着代理读一项，就会替那一项建一个代理
    const wrapped = Vue.reactive({ allFiles: raw })
    return { tree: { showTree: true, viewMode: 'files', projectId: 3, fileLoadRequest: 1, _treeLoadedBy: 1, loadError: null, allFiles: wrapped.allFiles }, reads: () => reads }
  }
  const perFile = []
  for (const n of [30, 300]) {
    const { tree, reads } = make(n)
    const h = host({ $refs: { fileTree: tree } })
    h.vm.registerOverviewTree()
    let done
    tree._fileLoadPromise = new Promise((r) => { done = r })
    const loading = h.store.loadOverviewPart(3, 'files')
    await new Promise((r) => setImmediate(r))
    h.vm.syncOverviewFiles({ projectId: 3 }) // 树回来的同一拍里发的 awd:files-changed
    const once = reads()
    done(); await loading
    assert.equal(reads(), once, '不扫第二遍')
    perFile.push(once / n)
    const { data } = h.store.overviewPart(3, 'files')
    assert.equal(data.recent.length, 6)
    assert.equal(data.total, n)
    for (const x of [data, data.recent, data.recent[0], data.rootNames]) assert.equal(Vue.isReactive(x), false)
  }
  assert.ok(perFile[1] <= perFile[0] + 0.5, `每个文件读几次不随总数涨：${perFile}`)
})

test('打开项目：没有标签可恢复时第一次渲染之前就归概览，任务与档案当场发出；有标签、直链带别的东西时等恢复', async () => {
  const start = (query, { snap = null, over = {} } = {}) => {
    const h = host({ tabsRestored: false, canWriteProject: true, tabSnapshotKey: () => 'k', ...over }, { api: { getProjectTasks: async () => ({ data: { tasks: [] } }), getProjectProfile: async () => ({ data: { fields: [] } }) } })
    const { tabSnapshotMethods } = h.app.load('pages/project-overview/tabSnapshot.js')
    h.vm.$tabStorage = { getStorageSync: () => snap }
    h.vm.hasTabsToRestore = tabSnapshotMethods.hasTabsToRestore
    h.vm.startOverviewEarly(query)
    return [h.vm.tabsRestored, h.app.names(), h]
  }
  const [restored, names, h] = start({ id: '3' })
  assert.deepEqual([restored, names], [true, ['getProjectTasks', 'getProjectProfile']], '同步就发，不等项目信息')
  // 后面主列挂载、项目信息回来各要一次，都不多发
  await Promise.all([h.store.loadOverviewPart(3, 'profile'), h.app.load('utils/taskStore.js').loadProjectTasks(3)])
  await h.app.load('utils/taskStore.js').loadProjectTasks(3)
  assert.equal(h.app.calls.length, 2)
  assert.deepEqual(start({ id: '3', pane: 'files' })[0], true)
  assert.deepEqual(start({ id: '3' }, { snap: { left: [], right: [] } })[0], true)
  assert.deepEqual(start({ id: '3' }, { snap: { left: [{ id: 1 }] } }).slice(0, 2), [false, ['getProjectTasks']], '上次开着文档：不闪概览，也不为它取档案')
  for (const q of [{ id: '3', openFileId: '5' }, { id: '3', tab: 'calendar' }, { id: '3', pane: 'projects' }]) assert.equal(start(q)[0], false)
  assert.deepEqual(start({}, { over: { hasNamedProject: false } }).slice(0, 2), [false, []])
  assert.match(PAGE, /this\.startOverviewEarly\?\.\(query\)\s*this\.restoreTabSnapshot\(\)\.then\(/)
})

// ---- 资源管理器的真加载方法 + 真宿主接线 + 真主列：窄窗口里左栏会在加载途中被收起 ----
const TREE = readFileSync(new URL('../../src/components/FileTree.vue', import.meta.url), 'utf8')
const treeMethod = (head) => { const from = TREE.indexOf('\n    ' + head); return TREE.slice(from, TREE.indexOf('\n    },', from) + 7) }
function explorer(getProjectFiles) {
  const source = treeMethod('loadFiles() {') + treeMethod('async loadFilesRequest() {')
  const quiet = { log() {}, error() {}, warn() {} }
  const methods = new Function('getProjectFiles', 'getRecycleBinFiles', 'clearLocalPathCache', 'errorText', 'console', 'uni', `return ({${source}})`)(
    getProjectFiles, async () => [], () => {}, () => '', quiet, globalThis.uni)
  const tree = { projectId: 3, parentId: null, showTree: true, viewMode: 'files', fileLoadRequest: 0, allFiles: [], files: [], loadError: null, loading: false, buildTreeView: (all) => all, refreshProjectTags() {}, scheduleRefCountsFetch() {}, $t: (k) => k, ...methods }
  return { tree, unmount: () => { tree.fileLoadRequest++ } }
}
const FILES = [1, 2, 3].map((id) => ({ id, name: `证据${id}.docx`, fileType: 'docx', parentId: null, isFolder: false, updatedAt: `2026-12-1${id}T10:00:00` }))
/** 每次整树请求单独放行；owner 记是谁发的 */
async function narrow({ files = FILES, explorerOpen = true } = {}) {
  const reqs = []
  const ask = (owner) => () => new Promise((resolve, reject) => reqs.push({ owner, ok: () => resolve(files.map((f) => ({ ...f }))), fail: () => reject(new Error('net')) }))
  const h = host({ canWriteProject: true, $refs: {} }, { api: { getProjectFiles: ask('overview'), getProjectTasks: async () => ({ data: { tasks: [] } }), getProjectProfile: async () => ({ data: { fields: [] } }), getProjectConversations: async () => ({ data: { conversations: [] } }) } })
  globalThis.uni.$emit = (name, event) => { if (name === 'awd:files-changed') h.vm.syncOverviewFiles(event) }
  const ex = explorer(ask('explorer'))
  h.vm.registerOverviewTree()
  if (explorerOpen) { h.vm.$refs.fileTree = ex.tree; ex.tree.loadFiles() }
  const pane = mount(h.app.load('components/project-home/ProjectNextPane.vue').default, { projectId: 3, userId: 1, canEdit: true, accessReady: true, hasClientMembers: false })
  await settle()
  const collapse = async () => { ex.unmount(); delete h.vm.$refs.fileTree; await settle() }
  return { ...h, reqs, tree: ex.tree, pane, collapse, owners: () => reqs.map((r) => r.owner), rows: () => pane.$$('.next-file-row').length, noDrop: () => assert.equal(pane.$('.next-drop'), null) }
}

test('加载途中左栏被收起（资源管理器卸载、那次加载作废）：概览自己取，显示文件，全程不出现投放区', async () => {
  const w = await narrow()
  assert.deepEqual(w.owners(), ['explorer'])
  await w.collapse()
  w.reqs[0].ok(); await settle()
  assert.deepEqual(w.tree.allFiles, [], '资源管理器那份还是初始的空数组')
  w.noDrop()
  assert.deepEqual(w.owners(), ['explorer', 'overview'])
  w.reqs[1].ok(); await settle()
  assert.equal(w.pane.$('.next-hero-title').textContent.trim(), '证据3.docx')
  assert.equal(w.rows(), 2)
  w.noDrop()
})

test('资源管理器的加载失败、返回了但没写入、停到回收站：都不算「没有文件」，概览自己取', async () => {
  const cases = {
    失败: (w) => w.reqs[0].fail(),
    作废: (w) => { w.tree.fileLoadRequest++; w.reqs[0].ok() },
    回收站: (w) => { w.tree.viewMode = 'recycle'; w.tree.loadFiles(); w.reqs[0].ok() },
  }
  for (const [name, act] of Object.entries(cases)) {
    const w = await narrow()
    act(w); await settle()
    w.noDrop()
    assert.deepEqual(w.owners().filter((o) => o === 'overview'), ['overview'], name + '：自己取，且只取一次')
    w.reqs.at(-1).ok(); await settle()
    assert.equal(w.rows(), 2, name)
    w.noDrop()
    w.pane.unmount()
  }
})

test('被新一轮加载顶掉：等新的那次，不另发；别处发来「文件变了」而它还没加载完，也不拿空数组当真', async () => {
  const w = await narrow()
  globalThis.uni.$emit('awd:files-changed', { projectId: 3 })
  await settle()
  w.noDrop()
  w.tree.loadFiles()
  w.reqs[0].ok(); await settle()
  w.noDrop()
  w.reqs[1].ok(); await settle()
  assert.equal(w.rows(), 2)
  assert.deepEqual(w.owners(), ['explorer', 'explorer'])
})

test('左栏一直在：整树只请求一次；之后收起、再展开、再收起，文件组与主角都不变', async () => {
  const w = await narrow()
  w.reqs[0].ok(); await settle()
  assert.deepEqual(w.owners(), ['explorer'])
  const text = w.pane.text()
  assert.equal(w.rows(), 2)
  await w.collapse()
  assert.equal(w.pane.text(), text)
  const again = explorer(() => new Promise((resolve) => w.reqs.push({ owner: 'explorer', ok: () => resolve(FILES) })))
  w.vm.$refs.fileTree = again.tree
  again.tree.loadFiles(); await settle()
  assert.equal(w.pane.text(), text, '重新展开、它还没加载完')
  again.unmount(); delete w.vm.$refs.fileTree
  w.reqs.at(-1).ok(); await settle()
  assert.equal(w.pane.text(), text)
  w.noDrop()
  assert.deepEqual(w.owners(), ['explorer', 'explorer'], '概览没有为开合多取')
})

test('左栏一开始就收着：概览自己取一次；确实是空项目才画投放区，取失败、或回来的不是清单都不画', async () => {
  const w = await narrow({ explorerOpen: false })
  assert.deepEqual(w.owners(), ['overview'])
  w.noDrop()
  w.reqs[0].ok(); await settle()
  assert.equal(w.rows(), 2)
  w.pane.unmount()
  for (const explorerOpen of [true, false]) {
    const empty = await narrow({ files: [], explorerOpen })
    empty.noDrop()
    empty.reqs[0].ok(); await settle()
    assert.ok(empty.pane.$('.next-drop'))
    assert.equal(empty.reqs.length, 1)
    empty.pane.unmount()
  }
  const failed = await narrow({ explorerOpen: false })
  failed.reqs[0].fail(); await settle()
  failed.noDrop()
  assert.ok(failed.pane.$('.awd-inline-error'))
  const odd = host({}, { api: { getProjectFiles: async () => undefined } })
  await odd.store.loadOverviewPart(3, 'files')
  assert.ok(odd.store.overviewPart(3, 'files').error)
})

test('样式源码检查（不是真排版）——主列很窄（479px 以下）只收内边距，不藏文件组', () => {
  const css = readFileSync(new URL('../../src/components/project-home/project-next-pane.scss', import.meta.url), 'utf8')
  const narrowRules = css.match(/@container next-pane \(max-width: 479px\) \{([\s\S]*?)\n\}/)[1]
  assert.deepEqual(narrowRules.trim().split('\n').map((l) => l.trim()), ['.next-column { padding: var(--awd-space-4); }', '.next-hero { padding: var(--awd-space-4); }'])
  assert.doesNotMatch(css, /display: none/)
})

// ---- 顶栏切换器下拉：真模板 + 真方法 ----
test('切换器下拉能用键盘走完：动作项都在 Tab 次序里，回车 / 空格打开欢迎页并收起下拉，Esc 收起并把焦点还给按钮', async () => {
  const { Vue, t } = await import('./_overview-mount.mjs')
  const from = PAGE.indexOf('<view v-if="projectSwitcherOpen" class="switcher-menu')
  // uni 在 H5 上把 @tap 编译成 click
  const menu = PAGE.slice(from, PAGE.indexOf('<view v-if="isScratchWorkspace"', from)).replaceAll('@tap', '@click')
  const at = PAGE.indexOf('    onSwitcherMenuKeydown(event) {')
  const method = new Function(`return ({${PAGE.slice(at, PAGE.indexOf('\n    },', at) + 7)}}).onSwitcherMenuKeydown`)()
  const ran = []
  const el = document.createElement('div'); document.body.append(el)
  const run = (name) => function (arg) { this.projectSwitcherOpen = false; ran.push(typeof arg === 'string' ? name + ':' + arg : name) }
  const app = Vue.createApp({
    template: `<div><button class="project-switcher">v</button>${menu}</div>`,
    data: () => ({ projectSwitcherOpen: true, projectSwitcherQuery: '', switcherLoading: false, switcherLoadFailed: false, filteredSwitcherProjects: [{ id: 1, name: '甲案' }], hasNamedProject: true, isClientView: false }),
    methods: { onSwitcherMenuKeydown: method, goProjectHome: run('home'), openWelcomeTab: run('welcome'), openMatterArchive: run('archive'), goAllProjects: run('all'), closeProjectFromSwitcher: run('close'), switchToProject() {}, loadSwitcherProjects() {} },
  })
  app.directive('glass-through', {})
  app.config.globalProperties.$t = t
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  const vm = app.mount(el)
  const press = async (target, k) => { const e = new window.KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true }); target.dispatchEvent(e); await settle(); return e }
  const items = () => [...el.querySelectorAll('.switcher-menu [tabindex="0"]')]
  assert.equal(items().length, 6)
  assert.ok(items().every((i) => i.getAttribute('role') === 'button'))
  assert.ok(items()[1].classList.contains('switcher-welcome'), '「项目概览」之后就是「打开欢迎页」')
  const want = ['home', 'welcome', 'archive:export', 'archive:verify', 'all', 'close']
  for (const k of ['Enter', ' ']) {
    ran.length = 0
    for (let i = 0; i < want.length; i++) {
      vm.projectSwitcherOpen = true; await settle()
      items()[i].focus()
      const e = await press(document.activeElement, k)
      assert.ok(e.defaultPrevented)
      assert.equal(el.querySelector('.switcher-menu'), null)
    }
    assert.deepEqual(ran, want)
  }
  for (const pick of ['.switcher-search', '.switcher-welcome']) {
    vm.projectSwitcherOpen = true; await settle()
    el.querySelector(pick).focus()
    await press(document.activeElement, 'Escape')
    assert.equal(el.querySelector('.switcher-menu'), null)
    assert.equal(document.activeElement, el.querySelector('.project-switcher'))
  }
  // 搜索框里敲空格、回车照常，不当成点了哪一项
  vm.projectSwitcherOpen = true; await settle()
  ran.length = 0
  assert.equal((await press(el.querySelector('.switcher-search'), ' ')).defaultPrevented, false)
  assert.deepEqual(ran, [])
  app.unmount(); el.remove()
  const css = readFileSync(new URL('../../src/pages/project-overview/project-overview.scss', import.meta.url), 'utf8')
  assert.match(css, /\.switcher-item:focus-visible \{\s*outline:/)
})

test('共享参与人数：名单被拒之后不拿旧名单充数', () => {
  const count = (over) => host({ collabLinked: true, projectMembers: [{}, {}, {}], ...over }).vm.overviewSharedMemberCount
  assert.equal(count({}), 3)
  assert.equal(count({ projectMembersFailed: true }), null)
  assert.equal(count({ collabLinked: false }), null)
})

// ---- 桌面端：后面压着编辑器框体，utils/modalFocusGuard.js 的真实现 ----
/** jsdom 没有排版：只替它回答守卫要问的几何问题，判定逻辑全走守卫自己的 */
async function overEditorFrame(ctx, cover) {
  const { installModalFocusGuard, activeModalLayer } = await import('../../src/utils/modalFocusGuard.js')
  const style = document.createElement('style')
  style.textContent = '.switcher-mask, .tabs-plus-layer, .task-dialog-mask { position: fixed }'
  const frame = document.createElement('iframe'); frame.tabIndex = 0
  document.head.append(style); document.body.append(frame)
  const proto = window.Element.prototype, rects = proto.getClientRects
  proto.getClientRects = () => [{}]
  frame.getBoundingClientRect = () => ({ left: 0, top: 0, right: 800, bottom: 600, width: 800, height: 600 })
  document.elementFromPoint = () => cover() || frame
  installModalFocusGuard(document, window)
  ctx.after(() => { style.remove(); frame.remove(); proto.getClientRects = rects; delete document.elementFromPoint })
  return { frame, layer: () => activeModalLayer(document, window) }
}
const keyOn = async (k, over = {}) => {
  const e = new window.KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true, ...over })
  document.activeElement.dispatchEvent(e); await settle()
  return e
}

test('桌面端（编辑器框体被遮罩盖住，真焦点守卫）：Tab 依次走搜索框与六个动作项，到「打开欢迎页」按回车就打开；Shift+Tab 反向；Esc 还焦点；点遮罩收起', async (ctx) => {
  const { Vue, t } = await import('./_overview-mount.mjs')
  const from = PAGE.indexOf('<view v-if="projectSwitcherOpen" class="switcher-mask"')
  const markup = PAGE.slice(from, PAGE.indexOf('<view v-if="isScratchWorkspace"', from)).replaceAll('@tap', '@click')
  const names = ['trapSwitcherTab(open)', 'onSwitcherTab(event)', 'onSwitcherMenuKeydown(event)']
  const methods = new Function(`return ({${names.map((n) => { const at = PAGE.indexOf(`\n    ${n} {`); return PAGE.slice(at, PAGE.indexOf('\n    },', at) + 7) }).join('')}})`)()
  assert.match(PAGE, /\n {4}projectSwitcherOpen: 'trapSwitcherTab',/)
  assert.match(PAGE, /beforeUnmount\(\) \{[\s\S]{0,1300}this\.trapSwitcherTab\?\.\(false\)/)
  const ran = []
  const run = (name) => function () { this.projectSwitcherOpen = false; ran.push(name) }
  const el = document.createElement('div'); document.body.append(el)
  const app = Vue.createApp({
    template: `<div><button class="project-switcher">v</button>${markup}</div>`,
    data: () => ({ projectSwitcherOpen: false, projectSwitcherQuery: '', switcherLoading: false, switcherLoadFailed: false, filteredSwitcherProjects: [{ id: 1, name: '甲案' }], hasNamedProject: true, isClientView: false }),
    watch: { projectSwitcherOpen: 'trapSwitcherTab' },
    methods: { ...methods, goProjectHome: run('home'), openWelcomeTab: run('welcome'), openMatterArchive: run('archive'), goAllProjects: run('all'), closeProjectFromSwitcher: run('close'), switchToProject() {}, loadSwitcherProjects() {} },
  })
  app.config.globalProperties.$t = t
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  const vm = app.mount(el)
  const mask = () => el.querySelector('.switcher-mask'), button = el.querySelector('.project-switcher')
  const { frame, layer } = await overEditorFrame(ctx, mask)
  const open = async () => { button.focus(); vm.projectSwitcherOpen = true; await settle(); assert.equal(layer(), mask(), '守卫确实认为遮罩盖住了框体') }
  const order = () => [el.querySelector('.switcher-search'), ...el.querySelectorAll('.switcher-item[tabindex="0"]')]

  await open()
  assert.equal(order().length, 7)
  for (const stop of [...order(), order()[0]]) { await keyOn('Tab'); assert.equal(document.activeElement, stop) }
  for (const stop of [...order()].reverse()) { await keyOn('Tab', { shiftKey: true }); assert.equal(document.activeElement, stop) }
  while (!document.activeElement.classList.contains('switcher-welcome')) await keyOn('Tab')
  await keyOn('Enter')
  assert.deepEqual(ran, ['welcome'])
  assert.equal(el.querySelector('.switcher-menu'), null)

  await open(); await keyOn('Tab'); await keyOn('Escape')
  assert.deepEqual([el.querySelector('.switcher-menu'), document.activeElement], [null, button])
  // 下拉是在编辑器里打字时打开的：守卫把焦点拉到遮罩上，Tab 与 Esc 照样管用
  await open()
  frame.focus(); await settle()
  assert.equal(document.activeElement, mask())
  await keyOn('Tab')
  assert.equal(document.activeElement, order()[0])
  frame.focus(); await settle(); await keyOn('Escape')
  assert.deepEqual([el.querySelector('.switcher-menu'), document.activeElement], [null, button])

  await open(); mask().click(); await settle()
  assert.equal(el.querySelector('.switcher-menu'), null)
  assert.equal((await keyOn('Tab')).defaultPrevented, false, '收起之后不再管 Tab')
  app.unmount(); el.remove()
})

test('「新建文档」菜单在同样的场景下：方向键与回车可用，Tab 与 Esc 收起菜单并把焦点还给按钮', async (ctx) => {
  const { Vue, t } = await import('./_overview-mount.mjs')
  const { parse } = await import('@vue/compiler-sfc')
  const { descriptor } = parse(readFileSync(new URL('../../src/components/TabsPlusMenu.vue', import.meta.url), 'utf8'))
  const options = new Function('setGlobalOverlay', 'FileTypeIcon', descriptor.script.content.replace(/^import.*$/gm, '').replace('export const', 'const').replace('export default', 'return'))(() => {}, { template: '<i></i>' })
  const el = document.createElement('div'); document.body.append(el)
  const chosen = []
  const app = Vue.createApp({ components: { Menu: { ...options, template: descriptor.template.content } }, template: '<button class="trigger">+</button><Menu ref="menu" @select="pick" />', methods: { pick: (k) => chosen.push(k) } })
  app.config.globalProperties.$t = t
  const vm = app.mount(el)
  const trigger = el.querySelector('.trigger')
  const { layer } = await overEditorFrame(ctx, () => el.querySelector('.tabs-plus-mask'))
  const open = async () => { trigger.focus(); await vm.$refs.menu.open({ anchor: null, trigger }); await settle(); assert.equal(layer(), el.querySelector('.tabs-plus-layer')) }
  await open()
  assert.equal(document.activeElement.dataset.key, 'docx')
  await keyOn('ArrowDown'); await keyOn('Enter')
  assert.deepEqual(chosen, ['xlsx'])
  assert.equal(document.activeElement, trigger)
  for (const over of [{}, { shiftKey: true }]) {
    await open()
    const e = await keyOn('Tab', over)
    assert.equal(el.querySelector('.tabs-plus-layer'), null)
    assert.equal(document.activeElement, trigger, '焦点还给打开它的按钮，不掉回页面开头')
    assert.ok(e.defaultPrevented, '浏览器不再从别处接着跳')
  }
  await open(); await keyOn('Escape')
  assert.equal(document.activeElement, trigger)
  app.unmount(); el.remove()
})

test('「新建文档」菜单在网页版（没有被盖住的框体）：Tab 同样收起并把焦点还给按钮，标签栏「＋」用的是同一个', async () => {
  const { Vue, t } = await import('./_overview-mount.mjs')
  const { parse } = await import('@vue/compiler-sfc')
  const { descriptor } = parse(readFileSync(new URL('../../src/components/TabsPlusMenu.vue', import.meta.url), 'utf8'))
  const options = new Function('setGlobalOverlay', 'FileTypeIcon', descriptor.script.content.replace(/^import.*$/gm, '').replace('export const', 'const').replace('export default', 'return'))(() => {}, { template: '<i></i>' })
  const el = document.createElement('div'); document.body.append(el)
  const app = Vue.createApp({ components: { Menu: { ...options, template: descriptor.template.content } }, template: '<div class="tabs-plus" tabindex="0">+</div><Menu ref="menu" />' })
  app.config.globalProperties.$t = t
  const vm = app.mount(el)
  const plus = el.querySelector('.tabs-plus')
  plus.focus(); await vm.$refs.menu.open({ anchor: null, trigger: plus }); await settle()
  const e = await keyOn('Tab')
  assert.ok(e.defaultPrevented)
  assert.equal(el.querySelector('.tabs-plus-layer'), null)
  assert.equal(document.activeElement, plus)
  app.unmount(); el.remove()
})

test('样式源码检查（不是真排版）——切换器下拉的两项案卷归档与「项目概览」「打开欢迎页」同字号同颜色；别的项不受影响', () => {
  const css = readFileSync(new URL('../../src/pages/project-overview/project-overview.scss', import.meta.url), 'utf8')
  const app = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')
  assert.match(css, /\n\.switcher-welcome text,\n\.switcher-archive text \{\s*color: var\(--awd-accent-text\);\s*font-size: var\(--awd-font-size-body\);\s*\}/)
  assert.match(css, /\n\.switcher-home \{[^}]*text \{\s*color: var\(--awd-accent-text\);\s*font-size: 13px;/)
  assert.match(app, /--awd-font-size-body: 13px;/)
  assert.equal(css.split('switcher-archive').length - 1, 1)
  // 只有这两项带这个类：项目行、空态、错误行、「关闭项目」都不带
  const items = [...PAGE.matchAll(/class="([^"]*\bswitcher-archive\b[^"]*)"[^>]*@tap="([^"]*)"/g)].map((m) => [m[1], m[2]])
  assert.deepEqual(items, [['switcher-item switcher-archive', "openMatterArchive('export')"], ['switcher-item switcher-archive', "openMatterArchive('verify')"]])
})

test('「左栏概览正开着」传给主列：开着才为真，收起、别的面板、对话模式都不算；直链页恒为真', () => {
  const open = (over) => host({ leftPaneKey: 'home', sidebarCollapsed: false, ...over }).vm.overviewHomeOpen
  assert.equal(open({}), true)
  for (const over of [{ sidebarCollapsed: true }, { leftPaneKey: 'files' }, { isChatMode: true }]) assert.equal(open(over), false)
  assert.match(PAGE, /<ProjectNextPane[\s\S]{0,800}:home-open="overviewHomeOpen"/)
  assert.match(readFileSync(new URL('../../src/pages/project-home/project-home.vue', import.meta.url), 'utf8'), /<ProjectNextPane[\s\S]{0,500}\n\s+home-open\n/)
})

test('样式源码检查（不是真排版）——左栏错误框上边距：上面没有案件信息块时补 12px，与接在它下面时相同；别的行不变', () => {
  const css = readFileSync(new URL('../../src/components/project-home/project-home-pane.scss', import.meta.url), 'utf8')
  const pane = readFileSync(new URL('../../src/components/project-home/ProjectHomePane.vue', import.meta.url), 'utf8')
  const header = readFileSync(new URL('../../src/components/project-home/ProfileHeader.vue', import.meta.url), 'utf8')
  assert.match(css, /\.home-error-line:first-child \{\s*padding-top: var\(--awd-space-3\);\s*\}/)
  assert.match(header, /\.profile-header \{\s*padding: var\(--awd-space-2\) var\(--awd-panel-pad-x\) var\(--awd-space-3\);/, '接在案件信息块下面时，间距来自它的下内边距')
  assert.match(css, /\.home-template-line \{\s*padding: 0 var\(--awd-panel-pad-x\) var\(--awd-space-3\);/)
  assert.equal(pane.split('home-error-line').length - 1, 1)
})

test('任务弹窗开没开传给主列：工作台与直链页都接了', () => {
  assert.match(PAGE, /<ProjectNextPane[\s\S]{0,900}:dialog-open="!!\(taskDialog && taskDialog\.visible\)"/)
  assert.match(readFileSync(new URL('../../src/pages/project-home/project-home.vue', import.meta.url), 'utf8'), /<ProjectNextPane[\s\S]{0,560}:dialog-open="dialog\.visible"/)
})
