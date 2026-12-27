// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 本机服务停着时打开项目：服务回来之后，按钮、编辑入口、项目名要一起回来（真机走查 W46）。
// 工作台两段真模板 + projectOverviewPane.js + 页面里真的四个读取方法，只假网络与主进程的健康信号。
import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { profileServer } from './_profile-server.mjs'
import { cleanup, i18nLikeProduct, loadApp, settle, t, Vue } from './_overview-mount.mjs'

const { parse } = createRequire(import.meta.url)('@vue/compiler-sfc')
const PAGE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const page = parse(PAGE).descriptor.template.content
const between = (from, to) => page.slice(page.indexOf(from), page.indexOf(to, page.indexOf(from)))
const CENTER = between('<view v-if="overviewCenter" class="project-next-host">', '<!-- 初始空状态')
const LEFT_PANE = (between('<ProjectHomePane', '/>') + '/>').replace(/v-else-if="[^"]*"/, 'v-if="overviewHomeOpen"')
/** 页面里的一个方法 / 计算属性 / watch，原样取出来跑 */
const from = (head, deps = {}) => {
  const i = PAGE.indexOf('\n    ' + head) + 1
  assert.ok(i > 0, head)
  const line = PAGE.slice(i, PAGE.indexOf('\n', i))
  const body = line.endsWith('},') ? line : PAGE.slice(i, PAGE.indexOf('\n    },', i) + 7)
  const name = head.match(/(\w+)\(/)[1]
  return new Function(...Object.keys(deps), `return ({${body}}).${name}`)(...Object.values(deps))
}
const quiet = { error() {}, warn() {} }
const realConsole = { warn: console.warn, error: console.error }
const mounted = new Set()
afterEach(() => { for (const off of [...mounted]) off(); cleanup(); Object.assign(console, realConsole) })

const OWNER = { id: 7, role: 'USER' }
/** down：服务停着，什么都连不上。member：项目是别人建的，能不能写要看成员名单 */
function world({ member = false } = {}) {
  const db = { tasks: [], fields: { client: '甲公司', nextStep: '跟法官通个气' }, nextId: 1 }
  const server = profileServer(db)
  // only：只有这几样读不到；hold：这几样挂着不回，直到 w.release() 按失败收场，或 w.release(true) 读到
  const w = { down: true, only: null, hold: [], held: [], reads: [] }
  const fail = () => { throw { errMsg: 'request:fail' } }
  const read = (name, get) => async (...args) => {
    w.reads.push(name)
    if (w.hold.includes(name)) { if (!await new Promise((r) => w.held.push(r))) fail(); return get(...args) }
    if (w.only ? w.only.includes(name) : w.down) fail()
    return get(...args)
  }
  w.release = (ok = false) => { w.hold = []; for (const go of w.held.splice(0)) go(ok) }
  w.api = {
    getProject: read('project', (id) => ({ id, name: '丙案', userId: member ? 1 : 7 })),
    getCurrentUser: read('user', () => ({ code: 0, data: OWNER })),
    getProjectMembers: read('members', () => ({ code: 0, data: [{ userId: 7, role: 'PARTICIPANT' }] })),
    getProjectProfile: read('profile', () => ({ data: { fields: server.fields() } })),
    getProjectTasks: read('tasks', () => ({ data: { tasks: [{ id: 1, projectId: 3, title: '准备庭前会议', status: 'OPEN', dueDate: '2099-01-05' }] } })),
    getProjectFiles: read('files', () => []),
    getProjectConversations: read('conversations', () => ({ data: { conversations: [] } })),
    getProjectOverviewStats: read('stats', () => ({ data: {} })),
    getVersionTimeline: read('versions', () => ({ data: { versions: [] } })),
    getMyProjects: read('mine', () => [{ id: 3, name: '丙案', myRole: 'PARTICIPANT', userId: 1 }]),
  }
  w.count = (name) => w.reads.filter((r) => r === name).length
  return w
}
/** 主进程的健康信号 */
function health(state = 'healthy') {
  const listeners = new Set()
  let now = { state, ok: state === 'healthy' }
  return {
    api: { getHealth: async () => now, onHealthChanged: (fn) => { listeners.add(fn); return () => listeners.delete(fn) } },
    say(next) { now = { state: next, ok: next === 'healthy' }; for (const fn of [...listeners]) fn(now) },
    listeners,
  }
}

function start(component, el) {
  const app = Vue.createApp(component)
  app.mixin(i18nLikeProduct)
  app.config.globalProperties.$i18n = { locale: 'zh-CN' }
  app.config.globalProperties.$te = (key) => t(key) !== key
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  app.config.warnHandler = (msg) => { if (/Failed to resolve|not defined|Invalid prop/.test(msg)) throw new Error(msg) }
  const vm = app.mount(el)
  const off = () => { if (mounted.delete(off)) { app.unmount(); el.remove() } }
  mounted.add(off)
  return { vm, off }
}

async function openWorkbench(w, { backend = null, desktop = true } = {}) {
  Object.assign(console, quiet)
  const app = loadApp({ api: w.api, desktop, host: backend ? { backend } : {} })
  const mod = app.load('pages/project-overview/projectOverviewPane.js')
  const { loadProjectTasks } = app.load('utils/taskStore.js')
  const el = document.createElement('div'); document.body.append(el)
  const { vm, off } = start({
    components: { ProjectNextPane: app.load('components/project-home/ProjectNextPane.vue').default, ProjectHomePane: app.load('components/project-home/ProjectHomePane.vue').default },
    template: `<div><h1>{{ project.name || $t('workbench.unnamedProject') }}</h1>${LEFT_PANE}${CENTER}</div>`,
    data: () => ({
      ...mod.projectOverviewPaneData(), projectId: 3, project: {}, hasNamedProject: true, projectInfoLoaded: false, isLooseWorkspace: false, splitMode: false, leftFiles: [], isChatMode: false, chatCanvasVisible: false,
      leftPaneKey: 'home', sidebarCollapsed: false, isClientView: false, currentUser: {}, userDisplayName: '', permissionUserLoaded: false, localMode: desktop ? true : false,
      localProjectMembers: [], localProjectMembersLoaded: false, localProjectMembersProjectId: null, projectMembers: [],
      collabLinked: false, collabCloud: null, collabMemberBlocked: false, showAiPanel: false, rightPaneKey: 'ai', currentConversationId: null, chatHistoryList: [], loadingHistory: false, taskDialog: { visible: false },
    }),
    computed: { ...mod.projectOverviewPaneComputed, canWriteProject: from('canWriteProject() {') },
    methods: {
      ...mod.projectOverviewPaneMethods,
      loadProjectInfo: from('async loadProjectInfo() {', { getProject: w.api.getProject, recordProjectVisit() {}, syncRecentToMenuFetching() {}, loadProjectTasks, console: quiet }),
      loadRealUserInfo: from('async loadRealUserInfo() {', { getCurrentUserApi: w.api.getCurrentUser, console: quiet }),
      loadProjectMembers: from('async loadProjectMembers() {', { getProjectMembers: w.api.getProjectMembers, getCloudMembers: async () => ({}), mergeMembers: (a) => a, console: quiet }),
      startActivityTracking() {}, checkAdoptConflict() {}, async fetchCollabState() {}, async ensureStagingFolder() {}, loadStagingFiles() {}, hasTabsToRestore: () => false,
      openTaskDialog() {}, toggleLeftPane() {}, onTaskOpenFile() {}, openConversationInPanel() {},
    },
    watch: { overviewUnread: from('overviewUnread(unread) {') },
    // 与页面 onLoad 同样的先后
    created() { this.registerOverviewTree(); this.recallOverviewAccess(); this.loadProjectInfo(); this.loadRealUserInfo(); this.startOverviewEarly({ id: '3' }) },
    beforeUnmount() { this._collabDisposed = true; this.unregisterOverviewTree() },
  }, el)
  await settle()
  const $ = (s) => el.querySelector(s)
  return { vm, el, $, off, state: () => [$('h1').textContent, !!$('.next-complete'), !!$('.next-add-task'), !!$('.profile-edit-btn')] }
}
const GONE = ['未命名项目', false, false, false], BACK = ['丙案', true, true, true]

test('服务停着时打开项目，回来后点「重试」（左栏或中栏）：完成、添加任务、编辑入口、项目名一起回来', async () => {
  for (const [desktop, member] of [[true, false], [true, true], [false, false]]) for (const where of ['.project-home-pane', '.project-next-pane']) {
    const w = world({ member })
    const at = await openWorkbench(w, { desktop })
    assert.deepEqual(at.state(), GONE)
    const row = at.$(where + ' .awd-inline-error')
    if (!row) { assert.ok(!desktop, '桌面本机两栏都给「重试」'); at.off(); continue }
    row.click(); await settle()
    assert.deepEqual(at.state(), GONE, '服务还没回来，点了也不变')
    w.down = false
    at.$(where + ' .awd-inline-error').click(); await settle()
    assert.deepEqual(at.state(), BACK, `${where} 桌面 ${desktop} 成员 ${member}`)
    assert.equal(at.$('.awd-inline-error'), null)
    at.off()
  }
})

test('本机服务自己恢复：不用点就回来；没有轮询；离开页面就不再听', async () => {
  const w = world(), service = health('degraded')
  const at = await openWorkbench(w, { backend: service.api })
  assert.deepEqual(at.state(), GONE)
  for (const state of ['restarting', 'starting']) { service.say(state); await settle() }
  assert.equal(w.count('project'), 1, '还没好就不试')
  w.down = false
  service.say('healthy'); await settle()
  assert.deepEqual(at.state(), BACK)
  assert.equal(at.$('.awd-inline-error'), null)
  const sent = w.reads.length
  service.say('degraded'); service.say('healthy'); await settle()
  assert.equal(w.reads.length, sent, '都读到了：服务再起落也不重读')
  at.off()
  assert.equal(service.listeners.size, 0)
})

test('服务是好的、却一直读不到：只自己再试一次，之后等下一次恢复，不会停不下来', async () => {
  const w = world(), service = health('healthy')
  const at = await openWorkbench(w, { backend: service.api })
  for (let i = 0; i < 5; i++) await settle()
  assert.equal(w.count('project'), 2)
  service.say('degraded'); service.say('healthy'); for (let i = 0; i < 3; i++) await settle()
  assert.equal(w.count('project'), 3)
  assert.deepEqual(at.state(), GONE)
})

test('没有健康信号（网页端）：切走窗口再回来也会重读项目信息；读到了就不再读', async () => {
  const w = world()
  const at = await openWorkbench(w)
  w.down = false
  window.dispatchEvent(new window.Event('focus')); document.dispatchEvent(new window.Event('visibilitychange')); await settle()
  assert.equal(at.$('h1').textContent, '丙案')
  assert.equal(w.count('project'), 2, '两个事件只算一次')
  window.dispatchEvent(new window.Event('focus')); await settle()
  assert.equal(w.count('project'), 2)
})

test('打不开的项目不反复读', async () => {
  const w = world()
  for (const name of ['getProject', 'getProjectProfile']) w.api[name] = async () => { w.reads.push(name); throw Object.assign(new Error('无权访问该项目'), { code: 1, reason: 'FORBIDDEN' }) }
  w.down = false
  const at = await openWorkbench(w, { backend: health('healthy').api })
  window.dispatchEvent(new window.Event('focus')); await settle()
  assert.equal(w.count('getProject'), 1)
  assert.match(at.el.textContent, /打不开这个项目/)
})

test('直链页同样：身份没读到先按客户处理，点「重试」之后按钮与编辑入口回来', async () => {
  Object.assign(console, quiet)
  const w = world({ member: true })
  const app = loadApp({ api: w.api, desktop: true, blank: ['components/calendar/TaskDialog.vue', 'components/TabsPlusMenu.vue'], fake: { 'utils/recentProjects.js': { recordProjectVisit() {} } } })
  const el = document.createElement('div'); document.body.append(el)
  const component = app.load('pages/project-home/project-home.vue').default
  const { vm } = start(component, el)
  component.onLoad.call(vm, { id: '3' }); await settle()
  assert.equal(el.querySelector('.next-complete'), null)
  w.down = false
  el.querySelector('.awd-inline-error').click(); await settle()
  assert.ok(el.querySelector('.next-complete') && el.querySelector('.next-add-task') && el.querySelector('.profile-edit-btn'))
  assert.match(el.querySelector('.home-topbar-title').textContent, /丙案/)
})

// ---- 案件信息读到了，项目信息或当前用户没读到 ----
test('只有项目信息、或只有当前用户没读到：照样有「重试」可点，点了就都回来', async () => {
  for (const missing of ['project', 'user']) for (const desktop of [true, false]) {
    const w = world(); w.only = [missing]
    const at = await openWorkbench(w, { desktop })
    const which = `${missing} 桌面 ${desktop}`
    assert.equal(at.$('.next-complete'), null, which)
    const rows = at.el.querySelectorAll('.awd-inline-error')
    assert.equal(rows.length, 1, which + '：只说一遍')
    w.only = []
    rows[0].click(); await settle()
    assert.deepEqual(at.state(), BACK, which)
    assert.equal(at.$('.awd-inline-error'), null)
    at.off()
  }
})

test('中间开着文档时由左栏给「重试」；左栏也没开概览、按客户处理时，中间只给「重试」，不把任务画出来', async () => {
  const w = world(); w.only = ['project']
  const at = await openWorkbench(w)
  at.vm.leftFiles = [{ id: 9 }]; await settle()
  assert.equal(at.$('.project-next-pane'), null)
  w.only = []
  at.$('.project-home-pane .awd-inline-error').click(); await settle()
  assert.equal(at.$('h1').textContent, '丙案')
  assert.ok(at.$('.profile-edit-btn'))
  assert.equal(at.$('.awd-inline-error'), null)
  at.off()

  const web = world(); web.only = ['project']
  const other = await openWorkbench(web, { desktop: false })
  other.vm.leftPaneKey = 'files'; await settle()
  assert.equal(other.vm.overviewIsClient, true)
  assert.equal(other.$('.project-next-host').textContent.trim(), t('projects.loadFailedRetry'))
  web.only = []
  other.$('.awd-inline-error').click(); await settle()
  assert.ok(other.$('.next-complete'))
})

test('键盘在左栏点「重试」：错误行撤掉后焦点到编辑入口', async () => {
  const w = world(); w.only = ['project']
  const at = await openWorkbench(w)
  at.vm.leftFiles = [{ id: 9 }]; await settle()
  at.$('.awd-inline-error [tabindex="0"]').focus()
  w.only = []
  at.$('.awd-inline-error').click(); await settle()
  assert.equal(document.activeElement, at.$('.profile-edit-btn'))
})

test('服务报健康时项目信息的请求还挂着、随后才失败：仍会自己再试一次；另一样还在读时也一样', async () => {
  for (const [hold, only, ok] of [[['project'], ['profile']], [['user'], ['project']], [['user'], ['project'], true], [['project'], []]]) {
    const w = world(), service = health('starting')
    w.hold = [...hold]; w.only = [...only]
    const at = await openWorkbench(w, { backend: service.api })
    service.say('healthy'); await settle()
    const before = w.count('project')
    assert.equal(before, 1, '还有挂着的：先不用掉这一次')
    w.only = []; w.release(ok); for (let i = 0; i < 3; i++) await settle()
    assert.deepEqual(at.state(), BACK, String([hold, only, ok]))
    at.off()
  }
})

test('回前台重读的那次还挂着时服务报健康、随后又失败：也再试一次', async () => {
  const w = world(), service = health('degraded')
  const at = await openWorkbench(w, { backend: service.api })
  w.down = false; w.hold = ['project']
  window.dispatchEvent(new window.Event('focus')); await settle()
  service.say('healthy'); await settle()
  assert.equal(w.count('project'), 2)
  w.release(); for (let i = 0; i < 3; i++) await settle()
  assert.deepEqual(at.state(), BACK)
})

test('成员名单没读到（能不能写要看它）：点「重试」连它一起重读', async () => {
  const w = world({ member: true }); w.only = ['members', 'profile']
  const at = await openWorkbench(w)
  // 页面里协作状态回来之后才读名单；这里补上那一次
  await at.vm.loadProjectMembers(); await settle()
  assert.equal(at.vm.projectMembersFailed, true)
  assert.equal(at.$('.next-complete'), null)
  w.only = []
  at.$('.awd-inline-error').click(); await settle()
  assert.deepEqual(at.state(), BACK)
})

test('从设置等页面返回（没有窗口聚焦事件）：也重读没读到的项目信息', async () => {
  const w = world(); w.only = ['project']
  const at = await openWorkbench(w)
  w.only = []
  at.vm.refreshProjectOverview(); await settle()
  assert.deepEqual(at.state(), BACK)
})

async function openHomePage(w) {
  Object.assign(console, quiet)
  const app = loadApp({ api: w.api, desktop: true, blank: ['components/calendar/TaskDialog.vue', 'components/TabsPlusMenu.vue'], fake: { 'utils/recentProjects.js': { recordProjectVisit() {} } } })
  const el = document.createElement('div'); document.body.append(el)
  const component = app.load('pages/project-home/project-home.vue').default
  const { vm } = start(component, el)
  component.onLoad.call(vm, { id: '3' }); await settle()
  return { vm, el, $: (s) => el.querySelector(s) }
}

test('直链页只有「我的项目」没读到：有「重试」可点，点了就回来', async () => {
  const w = world({ member: true }); w.only = ['mine']
  const at = await openHomePage(w)
  assert.equal(at.$('.next-complete'), null)
  assert.equal(at.el.querySelectorAll('.awd-inline-error').length, 1)
  w.only = []
  at.$('.awd-inline-error').click(); await settle()
  assert.ok(at.$('.next-complete') && at.$('.profile-edit-btn'))
  assert.equal(at.$('.awd-inline-error'), null)
})

test('直链页在左栏点「重试」：中间没读到的任务也一起回来', async () => {
  const w = world({ member: true }); w.only = ['profile', 'tasks']
  const at = await openHomePage(w)
  assert.equal(at.$('.next-task-row'), null)
  w.only = []
  at.$('.home-side .awd-inline-error').click(); await settle()
  assert.ok(at.$('.next-task-row'))
  assert.equal(at.$('.awd-inline-error'), null)
})
