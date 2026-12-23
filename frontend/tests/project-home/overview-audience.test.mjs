// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览给谁看：客户的首屏没有任务；律师首帧就有，不等身份确认（dev-board#2641 第五轮）。
import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { overviewAudience, overviewCenterMode, recallAccess, rememberAccess, OVERVIEW_ACCESS_KEY } from '../../src/pages/project-overview/overviewAudience.js'
import { cleanup, loadApp, settle, t, Vue } from './_overview-mount.mjs'

const require = createRequire(import.meta.url)
const { parse } = require('@vue/compiler-sfc')
const PAGE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
let unmount = null
afterEach(() => { if (unmount) unmount(); unmount = null; cleanup() })

test('身份判定：客户信号最先；能立刻判断的不等；读不到名单按客户；都没有就是未知', () => {
  const who = overviewAudience
  assert.equal(who({}), 'unknown')
  for (const k of ['canWrite', 'localDesktop', 'ownsProject', 'remembered', 'settled']) assert.equal(who({ [k]: true }), 'lawyer', k)
  for (const k of ['clientView', 'clientRole']) assert.equal(who({ [k]: true, canWrite: true, localDesktop: true, ownsProject: true, remembered: true, settled: true }), 'client', k)
  assert.equal(who({ unreadable: true }), 'client')
  assert.equal(who({ unreadable: true, remembered: true }), 'client', '后端不给客户名单：上次的记录作不了数')
  assert.equal(who({ unreadable: true, localDesktop: true }), 'lawyer')
})

test('中栏放什么：客户只有自己打开左栏概览才换成主列；律师与左栏无关；未知时先挂上取数', () => {
  assert.equal(overviewCenterMode({ audience: 'client', homeOpen: false }), 'quiet')
  assert.equal(overviewCenterMode({ audience: 'client', homeOpen: true }), 'overview')
  for (const audience of ['lawyer', 'unknown']) for (const homeOpen of [true, false]) assert.equal(overviewCenterMode({ audience, homeOpen }), 'overview')
})

test('上次的身份：换了人就作废，确认是客户就抹掉，最多记 50 份', () => {
  let saved = rememberAccess(null, { who: 'user:1', userId: 1, projectId: 3, canEdit: true })
  saved = rememberAccess(saved, { who: 'user:1', userId: 1, projectId: 4, canEdit: false })
  assert.deepEqual(recallAccess(saved, 'user:1', 3), { userId: 1, canEdit: true })
  assert.deepEqual(recallAccess(saved, 'user:1', 4), { userId: 1, canEdit: false })
  assert.deepEqual(recallAccess(saved, 'user:1', 9), { userId: 1, canEdit: undefined })
  assert.equal(recallAccess(saved, 'user:2', 3), null)
  assert.equal(recallAccess(saved, '', 3), null)
  assert.equal(recallAccess('', 'user:1', 3), null)
  assert.equal(recallAccess(rememberAccess(saved, { who: 'user:1', userId: 1, projectId: 3, client: true }), 'user:1', 3).canEdit, undefined)
  assert.deepEqual(rememberAccess(saved, { who: 'user:2', userId: 2, projectId: 5, canEdit: true }).edit, { 5: true })
  for (let i = 100; i < 200; i++) saved = rememberAccess(saved, { who: 'user:1', userId: 1, projectId: i, canEdit: true })
  assert.equal(Object.keys(saved.edit).length, 50)
})

// ---- 工作台中栏那一段真模板 + 真宿主接线 + 真主列，只假掉网络与页面其余部分 ----
const page = parse(PAGE).descriptor.template.content
const from = page.indexOf('<view v-if="overviewCenter" class="project-next-host">')
const slice = page.slice(from, page.indexOf('<!-- 初始空状态', from))
const never = () => new Promise(() => {})
const day = (n) => { const d = new Date(); d.setDate(d.getDate() + n); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` }
const TASKS = [{ id: 1, projectId: 3, title: '核对签收单', dueDate: day(0), status: 'OPEN' }, { id: 2, projectId: 3, title: '回函', dueDate: day(3), status: 'OPEN' }]

async function workbench(over = {}, { storage = {}, desktop = false, tasks = TASKS } = {}) {
  const app = loadApp({ api: {
    getProjectTasks: async () => ({ data: { tasks } }), getProjectProfile: async () => ({ data: { fields: [] } }),
    getProjectFiles: async () => [], getProjectConversations: async () => ({ data: { conversations: [] } }),
  }, desktop })
  Object.assign(globalThis.uni, { getStorageSync: (k) => storage[k] ?? '', setStorageSync: (k, v) => { storage[k] = v } })
  const mod = app.load('pages/project-overview/projectOverviewPane.js')
  const Pane = app.load('components/project-home/ProjectNextPane.vue').default
  // 未知身份的起点：页面刚打开，什么请求都还没回来
  const data = {
    ...mod.projectOverviewPaneData(), projectId: 3, project: {}, hasNamedProject: true, splitMode: false, leftFiles: [], isChatMode: false, chatCanvasVisible: false,
    leftPaneKey: 'files', sidebarCollapsed: false, isClientView: false, currentUser: null, canWriteProject: false, localMode: null, tabsRestored: true,
    permissionUserLoaded: false, projectInfoLoaded: false, localProjectMembers: [], localProjectMembersLoaded: false, localProjectMembersProjectId: null, projectClientCount: 0,
    collabCloud: null, showAiPanel: false, rightPaneKey: 'ai', currentConversationId: null, chatHistoryList: [], loadingHistory: false, ...over,
  }
  const el = document.createElement('div'); document.body.append(el)
  const Root = {
    components: { ProjectNextPane: Pane }, template: `<div class="root">${slice}</div>`, data: () => data,
    computed: mod.projectOverviewPaneComputed, methods: { ...mod.projectOverviewPaneMethods, openTaskDialog() {}, onTaskOpenFile() {}, openConversationInPanel() {} },
    watch: { overviewAccessToRemember(s) { this.rememberOverviewAccess(s) } },
    created() { this.recallOverviewAccess() },
  }
  const instance = Vue.createApp(Root)
  instance.config.globalProperties.$t = t
  instance.config.globalProperties.$i18n = { locale: 'zh-CN' }
  instance.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  const vm = instance.mount(el)
  unmount = () => { instance.unmount(); el.remove() }
  await settle()
  return { vm, el, storage, app, text: () => el.textContent.replace(/\s+/g, ' ').trim(), rows: () => el.querySelectorAll('.next-task-row, .next-hero').length }
}

test('客户首屏：一行标题，没有任务、按钮、图标与链接；自己打开左栏概览才有任务，切走或收起又没有', async () => {
  const w = await workbench({ isClientView: true, leftPaneKey: 'dd-files' })
  assert.equal(w.text(), '选择文件开始工作')
  assert.equal(w.el.querySelector('.client-quiet .empty-title').textContent, '选择文件开始工作')
  assert.equal(w.el.querySelector('.project-next-pane'), null)
  assert.equal(w.el.querySelectorAll('button, image, svg, .empty-sub, .empty-welcome-link').length, 0)
  assert.deepEqual(w.app.calls, [], '也不为它取任务')
  w.vm.leftPaneKey = 'home'
  await settle()
  assert.match(w.text(), /核对签收单.*回函/)
  assert.equal(w.el.querySelectorAll('button').length, 0)
  w.vm.sidebarCollapsed = true
  await settle()
  assert.equal(w.text(), '选择文件开始工作')
  w.vm.sidebarCollapsed = false; w.vm.leftPaneKey = 'dd-files'
  await settle()
  assert.equal(w.text(), '选择文件开始工作')
})

test('客户上次停在概览：下次进来中间直接是概览（记忆行为照旧）', async () => {
  const w = await workbench({ isClientView: true, leftPaneKey: 'home' })
  assert.match(w.text(), /核对签收单/)
})

test('桌面本机：首帧就有主角和按钮，不等用户、项目、成员三个请求；第一次用也一样', async () => {
  const w = await workbench({}, { desktop: true })
  assert.equal(w.vm.permissionUserLoaded, false)
  assert.equal(w.el.querySelector('.next-hero-title').textContent.trim(), '核对签收单')
  assert.ok(w.el.querySelector('.next-complete'))
  const hero = w.el.querySelector('.next-hero')
  Object.assign(w.vm, { currentUser: { id: 1, role: 'USER' }, permissionUserLoaded: true, permissionUserSettled: true, projectInfoLoaded: true, canWriteProject: true })
  await settle()
  assert.equal(w.el.querySelector('.next-hero'), hero, '确认之后原地不动，不重画')
  assert.deepEqual(w.storage[OVERVIEW_ACCESS_KEY], { who: 'desktop', userId: 1, edit: { 3: true } })
})

test('桌面本机但还不知道我的编号：只有真的存在指派给某个人的任务才等，读到就画；记过一次以后不再等', async () => {
  const assigned = [{ ...TASKS[0], assigneeId: 8 }, { ...TASKS[1], assigneeId: 1 }]
  const w = await workbench({}, { desktop: true, tasks: assigned })
  assert.equal(w.rows(), 0, '不拿别人的任务当主角，也不闪错的')
  w.vm.currentUser = { id: 1, role: 'USER' }
  await settle()
  assert.equal(w.el.querySelector('.next-hero-title').textContent.trim(), '回函')
  unmount()
  // 今天到期的那件可能就是我的：不许先把明天那件没人负责的画成主角、再换掉
  const mixed = await workbench({}, { desktop: true, tasks: [{ ...TASKS[0], assigneeId: 1 }, { ...TASKS[1], dueDate: day(1) }] })
  assert.equal(mixed.rows(), 0)
  mixed.vm.currentUser = { id: 1, role: 'USER' }
  await settle()
  assert.equal(mixed.el.querySelector('.next-hero-title').textContent.trim(), '核对签收单')
  unmount()
  const again = await workbench({}, { desktop: true, tasks: assigned, storage: { [OVERVIEW_ACCESS_KEY]: { who: 'desktop', userId: 1, edit: {} } } })
  assert.equal(again.el.querySelector('.next-hero-title').textContent.trim(), '回函')
})

test('网页版：上次确认过、或项目主人就是当前登录用户，首帧就画；只读的上次记录不给写按钮', async () => {
  const user = { id: 1, role: 'USER' }
  const seen = await workbench({ currentUser: user }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:1', userId: 1, edit: { 3: true } } } })
  assert.ok(seen.el.querySelector('.next-complete'))
  unmount()
  const readonly = await workbench({ currentUser: user }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:1', userId: 1, edit: { 3: false } } } })
  assert.ok(readonly.el.querySelector('.next-hero'))
  assert.equal(readonly.el.querySelector('.next-complete'), null)
  unmount()
  const owner = await workbench({ currentUser: user, project: { id: 3, userId: 1 }, projectInfoLoaded: true }, { storage: { checkba_user: user } })
  assert.ok(owner.el.querySelector('.next-complete'), '不等 /auth/me 与成员名单')
  unmount()
  const other = await workbench({ currentUser: user }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:2', userId: 2, edit: { 3: true } } } })
  assert.equal(other.rows(), 0, '同一台浏览器换了登录用户，别人的记录不算数')
})

test('网页版首次进入、真的未知：先不画；确认是客户就一直不画，确认不是客户才画', async () => {
  const user = { id: 7, role: 'USER' }
  const storage = () => ({ checkba_user: user })
  const watch = (w) => { const seen = []; const mo = new window.MutationObserver(() => seen.push(w.text())); mo.observe(w.el, { childList: true, subtree: true, characterData: true }); return seen }
  const c = await workbench({ currentUser: user }, { storage: storage() })
  assert.equal(c.text(), '')
  const seen = watch(c)
  Object.assign(c.vm, { permissionUserLoaded: true, permissionUserSettled: true, projectInfoLoaded: true, project: { id: 3, userId: 1 }, projectMembersFailed: true }) // 后端不给客户成员名单
  await settle()
  assert.equal(c.text(), '选择文件开始工作')
  assert.ok(seen.every((s) => !/核对签收单|回函/.test(s)), '中途一次都没出现过任务')
  unmount()

  const l = await workbench({ currentUser: user }, { storage: storage() })
  Object.assign(l.vm, { permissionUserLoaded: true, permissionUserSettled: true, projectInfoLoaded: true, project: { id: 3, userId: 1 }, localProjectMembers: [{ userId: 7, role: 'READONLY' }], localProjectMembersLoaded: true })
  await settle()
  assert.match(l.text(), /核对签收单/)
  assert.deepEqual(l.storage[OVERVIEW_ACCESS_KEY].edit, { 3: false })
  Object.assign(l.vm, { permissionUserLoaded: false, localProjectMembersLoaded: false })
  await settle()
  assert.match(l.text(), /核对签收单/, '窗口切回来重查身份时不闪')
})

test('页面接线：onLoad 首帧之前就读出上次的身份；结论变了就记；没有为判断新发请求；客户默认左栏没有动过', () => {
  assert.match(PAGE, /this\.projectId = Number\(query\.id\)\s*this\.recallOverviewAccess\?\.\(\)/)
  assert.match(PAGE, /overviewAccessToRemember\(signature\) \{ this\.rememberOverviewAccess\(signature\) \}/)
  const wiring = readFileSync(new URL('../../src/pages/project-overview/projectOverviewPane.js', import.meta.url), 'utf8')
  assert.doesNotMatch(wiring, /services\/api\.js/)
  assert.match(PAGE, /\} else if \(user && user\.role === 'CLIENT'\) \{\s*this\.leftPaneKey = 'dd-files'/)
  assert.match(PAGE, /savedKey && user && user\.role === 'CLIENT'[\s\S]{0,260}this\.leftPaneKey = savedKey === 'projects' \? 'dd-files' : savedKey/)
})
