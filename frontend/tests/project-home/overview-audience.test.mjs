// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览给谁看：客户的首屏没有任务；律师首帧就有，不等身份确认（dev-board#2641 第五轮）。
import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { overviewAudience, overviewCenterMode, overviewProvisional, isRefusal, recallAccess, rememberAccess, OVERVIEW_ACCESS_KEY } from '../../src/pages/project-overview/overviewAudience.js'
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
  assert.deepEqual(rememberAccess(saved, { who: 'user:2', userId: 2, projectId: 5, canEdit: true, role: 'ADMIN', at: 9 }).projects, { 5: { canEdit: true, role: 'ADMIN', at: 9 } })
  for (let i = 100; i < 200; i++) saved = rememberAccess(saved, { who: 'user:1', userId: 1, projectId: i, canEdit: true, at: 1000 - i })
  assert.deepEqual([Object.keys(saved.projects).length, 100 in saved.projects, 199 in saved.projects], [50, true, false], '留最近确认的，不看编号大小')
})

// ---- 工作台中栏那一段真模板 + 真宿主接线 + 真主列，只假掉网络与页面其余部分 ----
const page = parse(PAGE).descriptor.template.content
const from = page.indexOf('<view v-if="overviewCenter" class="project-next-host">')
const slice = page.slice(from, page.indexOf('<!-- 初始空状态', from))
const homeFrom = page.indexOf('<ProjectHomePane')
const homeTag = page.slice(homeFrom, page.indexOf('/>', homeFrom) + 2).replace(/v-else-if="[^"]*"/, '')
const tabsShown = page.match(/v-show="([^"]*)" class="tabs-bar"/)[1]
const never = () => new Promise(() => {})
const day = (n) => { const d = new Date(); d.setDate(d.getDate() + n); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` }
const TASKS = [{ id: 1, projectId: 3, title: '核对签收单', dueDate: day(0), status: 'OPEN' }, { id: 2, projectId: 3, title: '回函', dueDate: day(3), status: 'OPEN' }]

async function workbench(over = {}, { storage = {}, desktop = false, tasks = TASKS, nextStep = '', files = [], conversations = [], api = {} } = {}) {
  const app = loadApp({ api: {
    getProjectTasks: async () => ({ data: { tasks } }), getProjectProfile: async () => ({ data: { fields: [{ fieldKey: 'nextStep', fieldValue: nextStep }] } }),
    getProjectFiles: async () => files, getProjectConversations: async () => ({ data: { conversations } }),
    getVersionTimeline: async () => ({ data: { versions: [{ sha: 'a', note: '内部版本', when: '2026-12-01T09:00:00' }] } }),
    getProjectOverviewStats: async () => ({ data: { memberCount: 9, backgroundRuns: [{ conversationId: 'c', status: 'RUNNING', updatedAt: '2026-12-20T09:00:00' }] } }), ...api,
  }, desktop })
  Object.assign(globalThis.uni, { getStorageSync: (k) => storage[k] ?? '', setStorageSync: (k, v) => { storage[k] = v } })
  const mod = app.load('pages/project-overview/projectOverviewPane.js')
  const Pane = app.load('components/project-home/ProjectNextPane.vue').default
  const Home = app.load('components/project-home/ProjectHomePane.vue').default
  // 未知身份的起点：页面刚打开，什么请求都还没回来
  const data = {
    ...mod.projectOverviewPaneData(), projectId: 3, project: {}, hasNamedProject: true, splitMode: false, leftFiles: [], isChatMode: false, chatCanvasVisible: false,
    leftPaneKey: 'files', sidebarCollapsed: false, isClientView: false, currentUser: null, canWriteProject: false, localMode: null, tabsRestored: true,
    permissionUserLoaded: false, projectInfoLoaded: false, localProjectMembers: [], localProjectMembersLoaded: false, localProjectMembersProjectId: null, projectClientCount: 0, projectMembers: [], collabLinked: false, leftHome: false,
    collabCloud: null, showAiPanel: false, rightPaneKey: 'ai', currentConversationId: null, chatHistoryList: [], loadingHistory: false, ...over,
  }
  const el = document.createElement('div'); document.body.append(el)
  const Root = {
    components: { ProjectNextPane: Pane, ProjectHomePane: Home }, template: `<div class="root"><div v-if="leftHome" class="left">${homeTag}</div><div v-show="${tabsShown}" class="tabs-bar"></div>${slice}</div>`, data: () => data,
    computed: mod.projectOverviewPaneComputed, methods: { ...mod.projectOverviewPaneMethods, openTaskDialog() {}, toggleLeftPane() {}, loadProjectMembers: async () => {}, onTaskOpenFile() {}, openConversationInPanel() {} },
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
  Object.assign(w.vm, { currentUser: { id: 1, role: 'USER' }, permissionUserLoaded: true, permissionUserSettled: true, projectInfoLoaded: true, project: { id: 3, userId: 1 }, canWriteProject: true })
  await settle()
  assert.equal(w.el.querySelector('.next-hero'), hero, '确认之后原地不动，不重画')
  const saved = w.storage[OVERVIEW_ACCESS_KEY]
  assert.ok(Math.abs(Date.now() - saved.projects[3].at) < 60000, '记着确认时间')
  assert.deepEqual({ ...saved, projects: { 3: { ...saved.projects[3], at: 0 } } }, { who: 'desktop', userId: 1, projects: { 3: { canEdit: true, role: 'OWNER', at: 0 } } })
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
  const again = await workbench({}, { desktop: true, tasks: assigned, storage: { [OVERVIEW_ACCESS_KEY]: { who: 'desktop', userId: 1, projects: {} } } })
  assert.equal(again.el.querySelector('.next-hero-title').textContent.trim(), '回函')
})

test('网页版：上次确认过、或项目主人就是当前登录用户，首帧就画；只读的上次记录不给写按钮', async () => {
  const user = { id: 1, role: 'USER' }
  const seen = await workbench({ currentUser: user }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:1', userId: 1, projects: { 3: { canEdit: true, role: 'PARTICIPANT', at: 1 } } } } })
  assert.ok(seen.el.querySelector('.next-complete'))
  unmount()
  const readonly = await workbench({ currentUser: user }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:1', userId: 1, projects: { 3: { canEdit: false, role: 'PARTICIPANT', at: 1 } } } } })
  assert.ok(readonly.el.querySelector('.next-hero'))
  assert.equal(readonly.el.querySelector('.next-complete'), null)
  unmount()
  const owner = await workbench({ currentUser: user, project: { id: 3, userId: 1 }, projectInfoLoaded: true }, { storage: { checkba_user: user } })
  assert.ok(owner.el.querySelector('.next-complete'), '不等 /auth/me 与成员名单')
  unmount()
  const other = await workbench({ currentUser: user }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:2', userId: 2, projects: { 3: { canEdit: true, role: 'PARTICIPANT', at: 1 } } } } })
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
  assert.deepEqual({ ...l.storage[OVERVIEW_ACCESS_KEY].projects[3], at: 0 }, { canEdit: false, role: 'READONLY', at: 0 })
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

// ---- 重查成员名单：真页面方法 + 真宿主接线 ----
const membersSource = PAGE.slice(PAGE.indexOf('    async loadProjectMembers() {'), PAGE.indexOf('    async onInviteMemberSuccess'))
function memberLoader(getProjectMembers) {
  const body = membersSource.slice(0, membersSource.lastIndexOf('    },') + 6)
  return new Function('getProjectMembers', 'getCloudMembers', 'mergeMembers', 'console', `return ({${body}}).loadProjectMembers`)(
    getProjectMembers, async () => ({ data: [] }), (a) => a, { error() {}, warn() {} })
}

test('客户重查成员名单期间结论不变：中栏一直是那一行，左栏身份一直是客户', async () => {
  const user = { id: 7, role: 'USER' }
  const w = await workbench({ currentUser: user, permissionUserLoaded: true, permissionUserSettled: true, projectInfoLoaded: true, project: { id: 3, userId: 1 }, projectMembersFailed: true }, { storage: { checkba_user: user } })
  assert.equal(w.vm.overviewIsClient, true)
  let refuse
  const load = memberLoader(() => new Promise((_, reject) => { refuse = () => reject(Object.assign(new Error('no'), { code: 403 })) }))
  const pending = load.call(w.vm)
  await settle()
  assert.equal(w.vm.overviewIsClient, true, '请求在途')
  assert.equal(w.text(), '选择文件开始工作')
  refuse(); await pending; await settle()
  assert.equal(w.vm.overviewIsClient, true)
})

test('律师变成客户：名单被后端拒绝就删掉这份案卷的记录；断网、超时不删', async () => {
  assert.deepEqual([{ code: 1 }, { status: 403 }, { status: 401 }, { status: 502 }, { code: 'ECONNRESET' }, new Error('offline'), null].map(isRefusal), [true, true, true, false, false, false, false])
  const user = { id: 1, role: 'USER' }
  const run = async (error) => {
    const w = await workbench({ currentUser: user, projectInfoLoaded: true }, { storage: { checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'user:1', userId: 1, projects: { 3: { canEdit: true, role: 'PARTICIPANT', at: 1 }, 4: { canEdit: true, role: 'PARTICIPANT', at: 1 } } } } })
    assert.equal(w.vm.overviewAudience, 'lawyer')
    await memberLoader(async () => { throw error }).call(w.vm)
    await settle()
    unmount()
    return Object.keys(w.storage[OVERVIEW_ACCESS_KEY].projects)
  }
  assert.deepEqual(await run(Object.assign(new Error('no'), { code: 1 })), ['4'])
  assert.deepEqual(await run(new Error('timeout')), ['3', '4'])
})

test('桌面端连着要登录的多用户后端（只有开发态）：localMode 没读到时按未知，记录按登录用户分；免登的本机不受影响', async () => {
  const user = { id: 7, role: 'USER' }
  const dev = await workbench({ currentUser: user }, { desktop: true, storage: { checkba_session_id: 's', checkba_user: user, [OVERVIEW_ACCESS_KEY]: { who: 'desktop', userId: 1, projects: { 3: { canEdit: true, role: 'PARTICIPANT', at: 1 } } } } })
  assert.equal(dev.vm.overviewAudience, 'unknown')
  dev.vm.localMode = true
  await settle()
  assert.equal(dev.vm.overviewAudience, 'lawyer')
  unmount()
  // 免登下在设置里改过昵称也会写会话用户，但没有会话编号
  const local = await workbench({}, { desktop: true, storage: { checkba_user: user } })
  assert.equal(local.vm.overviewAudience, 'lawyer')
})

// ---- 直链薄壳页 ----
/** 直链页的真脚本：组件换成记录 refresh 的假面板 */
function homePage({ getMyProjects, me = async () => ({ data: { id: 5 } }), user = '', desktop = false, session = '' }) {
  const source = readFileSync(new URL('../../src/pages/project-home/project-home.vue', import.meta.url), 'utf8')
  const script = source.match(/<script\b[^>]*>([\s\S]*?)<\/script\b[^>]*>/i)[1].replace(/^import.*$/gm, '').replace('export default', 'return')
  let onSession
  const names = ['ProjectHomePane', 'ProjectNextPane', 'TaskDialog', 'TabsPlusMenu', 'errorText', 'loadOverviewPart', 'overviewPart', 'importDroppedFiles', 'chooseAndImportFiles', 'createFile', 'recordProjectVisit']
  const options = new Function(...names, 'getMyProjects', 'getCurrentUser', 'fetchCurrentUser', 'canEditProfile', 'SLOW_MS', 'getSessionId', 'isDesktopHost', 'onSessionChanged', 'uni', 'console', script)(
    ...names.map(() => () => {}), getMyProjects, () => user, me, (role) => role === 'OWNER' || role === 'PARTICIPANT', 15000, () => session, () => desktop, (fn) => { onSession = fn; return () => { onSession = null } }, globalThis.uni, { warn() {} })
  const refreshed = []
  const pane = (name) => ({ template: '<i></i>', methods: { refresh() { refreshed.push(name) } } })
  const el = document.createElement('div'); document.body.append(el)
  const app = Vue.createApp({ ...options, components: { A: pane('左'), B: pane('中') }, template: '<div><A ref="pane" /><B ref="next" /></div>' })
  const vm = app.mount(el)
  vm.projectId = 3
  unmount = () => { app.unmount(); el.remove() }
  return { vm, refreshed, options, session: (e) => onSession(e), who: () => [vm.isClient, vm.canEdit, vm.accessReady] }
}

test('直链页：项目清单读失败、超时、或没有这份案卷，都按客户处理；读到了照角色来', async () => {
  const access = async (getMyProjects, user) => {
    const w = homePage({ getMyProjects, user })
    await w.vm.loadAccess()
    const got = w.who(); unmount()
    return got
  }
  assert.deepEqual(await access(async () => { throw new Error('timeout') }), [true, false, true])
  assert.deepEqual(await access(async () => []), [true, false, true])
  assert.deepEqual(await access(async () => [{ id: 3 }]), [true, false, true], '没有角色也不猜')
  assert.deepEqual(await access(async () => [{ id: 3, myRole: 'CLIENT_CONTACT' }]), [true, false, true])
  assert.deepEqual(await access(async () => [{ id: 3, myRole: 'OWNER', userId: 1 }]), [false, true, true])
  assert.deepEqual(await access(async () => [{ id: 3, myRole: 'OWNER', userId: 1 }], { id: 7, role: 'CLIENT' }), [true, false, true])
})

test('直链页重新可见：先重查身份、有了结论才刷新面板；变成客户时任务弹窗关掉', async () => {
  let answer = async () => [{ id: 3, myRole: 'PARTICIPANT' }]
  const w = homePage({ getMyProjects: () => answer(), user: { id: 7, role: 'USER' } })
  w.options.onShow.call(w.vm)
  await w.vm.loadAccess(); await settle()
  assert.deepEqual([w.who(), w.refreshed], [[false, true, true], []], '第一次可见不重复取')
  w.vm.openTask({ id: 1, assigneeName: '陆知微' })
  let reply; answer = () => new Promise((r) => { reply = r })
  w.options.onShow.call(w.vm); await settle()
  assert.deepEqual(w.refreshed, [], '身份没结论之前不取新的')
  assert.deepEqual(w.who(), [false, true, true], '旧内容照旧')
  reply([{ id: 3, myRole: 'CLIENT' }]); await settle()
  assert.deepEqual(w.who(), [true, false, true])
  assert.deepEqual(w.refreshed, ['左', '中'])
  assert.deepEqual({ ...w.vm.dialog }, { visible: false, task: null })
})

test('直链页：身份 15 秒没结论先按客户露面，迟到的结果回来再换成律师；换身份后重查，旧的那次结果不算', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const replies = []
  const w = homePage({ getMyProjects: () => new Promise((r) => replies.push(r)), user: { id: 7, role: 'USER' }, session: 's' })
  w.vm.loadAccess()
  ctx.mock.timers.tick(14900); await settle()
  assert.equal(w.vm.accessReady, false)
  ctx.mock.timers.tick(100); await settle()
  assert.deepEqual(w.who(), [true, false, true])
  replies[0]([{ id: 3, myRole: 'OWNER' }]); await settle()
  assert.deepEqual(w.who(), [false, true, true])
  w.vm.loadAccess()
  w.session({ otherTab: true }); await settle()
  assert.equal(w.vm.accessReady, false)
  assert.equal(replies.length, 3)
  replies[2]([{ id: 3, myRole: 'CLIENT' }]); await settle()
  replies[1]([{ id: 3, myRole: 'OWNER' }]); await settle()
  assert.deepEqual(w.who(), [true, false, true])
  ctx.mock.timers.reset()
})

// ---- 只凭上次的记录提前画 ----
test('只凭上次的记录：是「先画、还没确认」；本机、项目主人、能写、名单读到都算确定；记录作不了数时不算', () => {
  assert.equal(overviewProvisional({ remembered: true }), true)
  for (const k of ['canWrite', 'localDesktop', 'ownsProject', 'settled']) assert.equal(overviewProvisional({ remembered: true, [k]: true }), false, k)
  for (const k of ['clientView', 'clientRole', 'unreadable']) assert.equal(overviewProvisional({ remembered: true, [k]: true }), false, k)
  assert.equal(overviewProvisional({}), false)
})

const RECORD = () => ({ checkba_user: { id: 7, role: 'USER' }, [OVERVIEW_ACCESS_KEY]: { who: 'user:7', userId: 7, projects: { 3: { canEdit: true, role: 'PARTICIPANT', at: 1 } } } })
const RICH = {
  tasks: [TASKS[0], { ...TASKS[1], assigneeId: 8, assigneeName: '陆知微' }], nextStep: '跟法官通个气',
  files: [{ id: 1, name: '底稿.docx', fileType: 'docx', parentId: null, isFolder: false, updatedAt: '2026-12-11T10:00:00' }],
  conversations: [{ conversationId: 'c', title: '策略咨询' }],
}
const OTHERS = { permissionUserLoaded: true, permissionUserSettled: true, projectInfoLoaded: true, project: { id: 3, userId: 1 } }

test('记录说是律师、其实已经变成客户：确认前没有手填下一步、负责人、对话标题；确认后整页换成客户版，记录删掉', async () => {
  const w = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH })
  assert.equal(w.el.querySelector('.next-hero-title').textContent.trim(), '核对签收单', '任务照常首帧就有')
  assert.ok(w.el.querySelector('.next-complete'))
  assert.match(w.text(), /底稿/)
  assert.doesNotMatch(w.el.innerHTML, /跟法官|陆知微|策略咨询/)
  assert.equal(w.el.querySelector('.next-conversations'), null)
  Object.assign(w.vm, OTHERS)
  await memberLoader(async () => { throw Object.assign(new Error('no'), { code: 1 }) }).call(w.vm)
  await settle()
  assert.equal(w.text(), '选择文件开始工作')
  assert.deepEqual(w.storage[OVERVIEW_ACCESS_KEY].projects, {})
})

test('记录说是律师、实际仍是：确认后补出那三样，主角原地不动；之后重查身份也不再收走', async () => {
  const w = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH })
  const hero = w.el.querySelector('.next-hero')
  const before = hero.outerHTML
  Object.assign(w.vm, { ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true })
  await settle()
  for (const s of [/跟法官通个气/, /陆知微/, /策略咨询/]) assert.match(w.text(), s)
  assert.equal(w.el.querySelector('.next-hero'), hero)
  assert.equal(hero.outerHTML, before)
  Object.assign(w.vm, { localProjectMembersLoaded: false, canWriteProject: false })
  await settle()
  assert.equal(w.vm.overviewProvisional, true)
  for (const s of [/跟法官通个气/, /陆知微/, /策略咨询/]) assert.match(w.text(), s)
})

test('只凭记录、而主角该是手填的下一步：等确认，不先画别的主角；没有手填的下一步就照常', async () => {
  const w = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH, tasks: [TASKS[1]] })
  assert.equal(w.text(), '')
  Object.assign(w.vm, { ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true })
  await settle()
  assert.equal(w.el.querySelector('.next-hero').dataset.hero, 'next')
  unmount()
  const none = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH, tasks: [TASKS[1]], nextStep: '' })
  assert.equal(none.el.querySelector('.next-hero-title').textContent.trim(), '回函')
})

test('左栏等确认：只凭上次的记录时不画动态、对话标题、人数，也不发版本与统计请求；确认是律师才有，确认是客户就一直没有', async () => {
  const open = () => workbench({ currentUser: { id: 7, role: 'USER' }, leftHome: true, leftPaneKey: 'home' }, { storage: RECORD(), ...RICH })
  const left = (w) => w.el.querySelector('.left')
  const sent = (w) => w.app.names().filter((n) => ['getVersionTimeline', 'getProjectOverviewStats'].includes(n))
  const early = (w) => {
    assert.equal(w.vm.overviewProvisional, true)
    assert.equal(left(w).querySelector('.activity-feed'), null)
    assert.doesNotMatch(left(w).innerHTML, /内部版本|策略咨询|9 位/)
    assert.deepEqual(sent(w), [])
  }
  const lawyer = await open()
  early(lawyer)
  Object.assign(lawyer.vm, { ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true })
  await settle()
  for (const text of [/内部版本/, /策略咨询/]) assert.match(left(lawyer).textContent, text)
  assert.equal(sent(lawyer).length, 2)
  unmount()
  const client = await open()
  early(client)
  Object.assign(client.vm, { ...OTHERS, projectMembersFailed: true })
  await settle()
  assert.equal(left(client).querySelector('.activity-feed'), null)
  assert.doesNotMatch(left(client).innerHTML, /内部版本|策略咨询|9 位/)
  assert.deepEqual(sent(client), [])
})

test('样式源码检查（不是真排版）——客户安静首屏：标题落在改版前空态标题的高度（占位等于图标砖与两行小字）', () => {
  const css = readFileSync(new URL('../../src/pages/project-overview/project-overview.scss', import.meta.url), 'utf8')
  assert.match(css, /\.empty-logo-tile \{\s*width: 92px;\s*height: 92px;[\s\S]{0,120}border: 1px/)
  assert.match(css, /\.client-quiet::before \{\s*content: '';\s*flex: none;\s*height: 94px;/)
  assert.match(css, /\.client-quiet::after \{\s*@extend \.empty-sub;\s*content: '\\200b\\A\\200b';/)
  assert.doesNotMatch(css, /\.client-quiet \.empty-title \{/, '标题自己的上边距也照旧')
})

// ---- 当前用户读不到、请求一直不回 ----
const userSource = PAGE.slice(PAGE.indexOf('    async loadRealUserInfo() {'), PAGE.indexOf('\n    },', PAGE.indexOf('    async loadRealUserInfo() {')) + 7)
const userLoader = (getCurrentUserApi) => new Function('getCurrentUserApi', 'console', `return ({${userSource}}).loadRealUserInfo`)(getCurrentUserApi, { error() {} })
const shows = (w) => w.el.querySelector('.tabs-bar').style.display !== 'none'

test('只有「当前用户」读取失败：按客户处理，有一行标题和标签栏，不是一片空白；回前台重取成功就恢复成律师', async () => {
  const user = { id: 7, role: 'USER' }
  const known = { projectInfoLoaded: true, project: { id: 3, userId: 1 }, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true }
  for (const storage of [{ checkba_user: user }, RECORD()]) {
    const w = await workbench({ currentUser: user, ...known }, { storage, ...RICH, tasks: [TASKS[1]] })
    let reads = 0, answer = async () => { throw new Error('offline') }
    w.vm.$.ctx.loadRealUserInfo = userLoader(() => { reads++; return answer() })
    await w.vm.$.ctx.loadRealUserInfo.call(w.vm); await settle()
    assert.equal(w.vm.permissionUserFailed, true)
    assert.equal(w.text(), '选择文件开始工作')
    assert.ok(shows(w))
    // 又失败一次：重查途中与之后都不变
    let fail; answer = () => new Promise((_, reject) => { fail = () => reject(new Error('offline')) })
    w.vm.refreshProjectOverview(); w.vm.refreshProjectOverview(); await settle()
    assert.equal(reads, 2, '在途的不重发')
    assert.equal(w.text(), '选择文件开始工作')
    fail(); await settle()
    answer = async () => ({ code: 0, data: { id: 7, role: 'USER' } })
    w.vm.refreshProjectOverview()
    await settle()
    Object.assign(w.vm, { localProjectMembersLoaded: true, canWriteProject: true }); await settle()
    assert.equal(w.vm.permissionUserFailed, false)
    assert.equal(w.el.querySelector('.next-hero').dataset.hero, 'next')
    assert.ok(!shows(w), '主列有内容了，标签栏才收')
    w.vm.refreshProjectOverview(); await settle()
    assert.equal(reads, 3, '读到了就不再重取')
    unmount()
  }
})

test('回前台重取接在窗口聚焦与可见性变化上，离开页面就摘掉', async () => {
  const w = await workbench({ permissionUserFailed: true })
  let reads = 0
  w.vm.$.ctx.loadRealUserInfo = async () => { reads++ }
  w.vm.hasTabsToRestore = () => true
  w.vm.startOverviewEarly({ id: '3' })
  window.dispatchEvent(new window.Event('focus')); document.dispatchEvent(new window.Event('visibilitychange'))
  await settle()
  assert.equal(reads, 1, '两个事件只算一次')
  w.vm.unregisterOverviewTree()
  window.dispatchEvent(new window.Event('focus')); await settle()
  assert.equal(reads, 1)
})

test('身份请求一直不回：15 秒后按客户处理，不无限空白；迟到的结果回来照常恢复；确认之后每次重查重新起算', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const user = { id: 7, role: 'USER' }
  const w = await workbench({ currentUser: user }, { storage: { checkba_user: user } })
  w.vm.hasTabsToRestore = () => false
  w.vm.startOverviewEarly({ id: '3' })
  await settle()
  assert.equal(w.text(), '')
  assert.ok(shows(w), '空着的时候标签栏还在')
  ctx.mock.timers.tick(15000); await settle()
  assert.equal(w.text(), '选择文件开始工作')
  Object.assign(w.vm, { ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true })
  await settle()
  assert.ok(w.el.querySelector('.next-hero'))
  assert.equal(w.vm.overviewIdentityLate, false)
  // 确认过之后又重查，而这次挂住了：期限重新起算，不无限等
  Object.assign(w.vm, { localProjectMembersLoaded: false, canWriteProject: false })
  w.vm.armIdentityDeadline(); await settle()
  ctx.mock.timers.tick(14900); await settle()
  assert.equal(w.vm.overviewIdentityLate, false)
  ctx.mock.timers.tick(100); await settle()
  assert.equal(w.text(), '选择文件开始工作')
  w.vm.localProjectMembersLoaded = true; w.vm.onMembersConcluded(); await settle()
  assert.ok(w.el.querySelector('.next-hero'))
  ctx.mock.timers.tick(60000); await settle()
  assert.equal(w.vm.overviewIdentityLate, false, '有了结论就不再计时')
  ctx.mock.timers.reset()
})

test('接线：重查用户与成员都重新起算期限，名单有结论（读到或失败）就通知；当前用户还没读到时期限不提前撤', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const user = { id: 7, role: 'USER' }
  const w = await workbench({ currentUser: user, projectInfoLoaded: true }, { storage: { checkba_user: user } })
  let armed = 0
  const arm = w.vm.armIdentityDeadline
  w.vm.$.ctx.armIdentityDeadline = () => { armed++; arm() }
  const vm = new Proxy(w.vm, { get: (t, k) => (k === 'armIdentityDeadline' ? w.vm.$.ctx.armIdentityDeadline : t[k]) })
  await memberLoader(async () => ({ data: [{ userId: 7, role: 'PARTICIPANT' }] })).call(vm)
  assert.equal(armed, 1)
  ctx.mock.timers.tick(15000); await settle()
  assert.equal(w.vm.overviewIdentityLate, true, '名单到了，当前用户还没到')
  await userLoader(async () => { throw new Error('x') }).call(vm)
  assert.equal(armed, 2)
  ctx.mock.timers.reset()
})

test('网页端参与律师切回页签：先等成员名单有结论，之前不重取、也不画新的下一步与负责人；被改成客户就再也不画', async () => {
  const user = { id: 7, role: 'USER' }
  const db = { nextStep: '旧的下一步', name: '旧负责人' }
  const api = {
    getProjectProfile: async () => ({ data: { fields: [{ fieldKey: 'nextStep', fieldValue: db.nextStep }] } }),
    getProjectTasks: async () => ({ data: { tasks: [TASKS[0], { ...TASKS[1], assigneeId: 8, assigneeName: db.name }] } }),
  }
  const known = { currentUser: user, ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true }
  const w = await workbench(known, { storage: { checkba_user: user }, api })
  assert.match(w.text(), /旧的下一步/)
  Object.assign(db, { nextStep: '新的内部安排', name: '新负责人' })
  const back = (reply) => { w.vm.canWriteProject = false; const done = memberLoader(reply).call(w.vm); w.vm.refreshProjectOverview(); return done }
  let settleMembers
  const sent = w.app.calls.length
  const done = back(() => new Promise((_, reject) => { settleMembers = () => reject(Object.assign(new Error('no'), { code: 1 })) }))
  await settle()
  assert.equal(w.app.calls.length, sent, '名单没结论，一个都不重取')
  assert.match(w.text(), /旧的下一步/, '旧内容不闪')
  const seen = []; new window.MutationObserver(() => seen.push(w.text())).observe(w.el, { childList: true, subtree: true, characterData: true })
  settleMembers(); await done; await settle()
  assert.equal(w.text(), '选择文件开始工作')
  assert.ok(seen.every((t) => !/新的内部安排|新负责人/.test(t)))
  unmount()

  const still = await workbench(known, { storage: { checkba_user: user }, api })
  Object.assign(db, { nextStep: '又一条' })
  still.vm.canWriteProject = false
  const ok = memberLoader(async () => ({ data: [{ userId: 7, role: 'PARTICIPANT' }] })).call(still.vm)
  still.vm.refreshProjectOverview()
  await ok; still.vm.canWriteProject = true; await settle()
  assert.match(still.text(), /又一条/, '仍是律师：有结论后立刻取新的')
  unmount()
  // 开着左栏概览的客户：名单被拒也是结论，客户版的任务照样更新
  const client = await workbench({ ...known, leftPaneKey: 'home' }, { storage: { checkba_user: user }, api })
  client.vm.canWriteProject = false
  const before = client.app.names().filter((n) => n === 'getProjectTasks').length
  const no = memberLoader(async () => { throw Object.assign(new Error('no'), { code: 1 }) }).call(client.vm)
  client.vm.refreshProjectOverview()
  await no; await settle()
  assert.ok(client.app.names().filter((n) => n === 'getProjectTasks').length > before)
  assert.doesNotMatch(client.el.innerHTML, /又一条|新负责人/)
  assert.match(PAGE, /this\.loadProjectMembers\(\)\s*this\.refreshProjectOverview\?\.\(\)/)
})

test('桌面本机与项目主人切回来：不等名单，当场就取新的', async () => {
  const owner = { id: 1, role: 'USER' }
  for (const [data, env] of [[{}, { desktop: true }], [{ currentUser: owner, project: { id: 3, userId: 1 }, projectInfoLoaded: true }, { storage: { checkba_user: owner } }]]) {
    const w = await workbench(data, env)
    const sent = w.app.calls.length
    w.vm.refreshProjectOverview(); await settle()
    assert.ok(w.app.calls.length > sent)
    unmount()
  }
})

test('任务弹窗开着时被改成客户：弹窗关掉，任务对象也不留', async () => {
  assert.match(PAGE, /overviewIsClient\(client\) \{ if \(client\) this\.closeTaskDialog\(\) \}/)
  const w = await workbench({ taskDialog: { visible: true, mode: 'edit', task: { id: 1, notes: '备注' }, presetFileIds: [] } })
  w.vm.closeTaskDialog()
  assert.deepEqual({ ...w.vm.taskDialog }, { visible: false, mode: 'edit', task: null, presetFileIds: [] })
})

test('同一页面换了账号（含另一个页签换的）：不拿内存里的旧用户当项目主人，重查后按新身份画；本页签自己退出时不再发请求', async () => {
  const owner = { id: 1, role: 'USER' }, other = { id: 7, role: 'USER' }
  const storage = { checkba_user: owner, checkba_session_id: 's1' }
  const w = await workbench({ currentUser: owner, project: { id: 3, userId: 1 }, projectInfoLoaded: true, permissionUserLoaded: true, permissionUserSettled: true, canWriteProject: true, projectMembers: [{}, {}] }, { storage, ...RICH })
  assert.match(w.text(), /跟法官通个气/)
  w.vm.registerOverviewTree()
  let reads = 0, reply
  w.vm.$.ctx.loadProjectMembers = () => memberLoader(async () => { throw Object.assign(new Error('no'), { code: 1 }) }).call(w.vm)
  w.vm.$.ctx.loadRealUserInfo = () => userLoader(() => { reads++; return new Promise((r) => { reply = () => r({ code: 0, data: other }) }) }).call(w.vm)
  Object.assign(storage, { checkba_user: other, checkba_session_id: 's2' })
  w.vm.canWriteProject = false
  w.app.changeSession({ otherTab: true })
  await settle()
  assert.notEqual(w.vm.overviewAudience, 'lawyer')
  assert.equal(w.vm.currentUser.id, 7)
  assert.doesNotMatch(w.el.innerHTML, /跟法官|核对签收单/)
  reply(); await settle()
  assert.equal(w.text(), '选择文件开始工作')
  assert.equal(reads, 1)
  delete storage.checkba_user; delete storage.checkba_session_id
  w.app.changeSession({ otherTab: false }); await settle()
  assert.equal(reads, 1, '自己退出：页面马上离开')
  w.app.changeSession({ otherTab: true }); await settle()
  assert.equal(reads, 2, '别的页签退出：问一次，由「未登录」的回包带去登录页')
  w.vm.unregisterOverviewTree()
  w.app.changeSession({ otherTab: true }); await settle()
  assert.equal(reads, 2)
})

test('直链页：角色已读到、「当前用户」却等过了 15 秒——先按客户放行，迟到的结论整体盖过去，律师不会被固定成客户', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  let reply
  const w = homePage({ getMyProjects: async () => [{ id: 3, myRole: 'PARTICIPANT' }], me: () => new Promise((r) => { reply = r }), desktop: true })
  w.vm.loadAccess(); await settle()
  ctx.mock.timers.tick(15000); await settle()
  assert.deepEqual(w.who(), [true, false, true])
  reply({ data: { id: 5 } }); await settle()
  assert.deepEqual([...w.who(), w.vm.userId], [false, true, true, 5])
  ctx.mock.timers.reset()
})

test('另一个页签重新登录同一账号：项目主人的主列立刻重画，不等「当前用户」；非主人的最多等 15 秒', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const user = { id: 1, role: 'USER' }
  for (const owner of [true, false]) {
    const storage = { checkba_user: user, checkba_session_id: 's1' }
    const w = await workbench({ currentUser: user, project: { id: 3, userId: owner ? 1 : 2 }, projectInfoLoaded: true, permissionUserLoaded: true, permissionUserSettled: true, canWriteProject: true, localProjectMembers: [{ userId: 1, role: 'PARTICIPANT' }], localProjectMembersLoaded: true }, { storage })
    w.vm.registerOverviewTree()
    w.vm.$.ctx.loadRealUserInfo = () => { w.vm.armIdentityDeadline(); return new Promise(() => {}) }
    w.vm.canWriteProject = false
    storage.checkba_session_id = 's2'
    w.app.changeSession({ otherTab: true })
    await settle()
    if (owner) assert.equal(w.el.querySelector('.next-hero-title').textContent.trim(), '核对签收单')
    ctx.mock.timers.tick(15000); await settle()
    assert.notEqual(w.text(), '')
    w.vm.unregisterOverviewTree()
    unmount()
  }
  // 期限到了，还在等的刷新一并放行
  const late = await workbench({ currentUser: user, project: { id: 3, userId: 1 }, projectInfoLoaded: true }, { storage: { checkba_user: user } })
  const sent = late.app.calls.length
  late.vm._overviewRefreshDue = true
  late.vm.armIdentityDeadline()
  ctx.mock.timers.tick(15000); await settle()
  assert.ok(late.app.calls.length > sent)
  ctx.mock.timers.reset()
})

test('保存前的身份重查：本机与项目主人不发请求；其余等名单有结论，名单挂住最多等 15 秒', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  const user = { id: 7, role: 'USER' }
  let reads = 0
  const run = async (data, reply, env = {}) => {
    const w = await workbench({ currentUser: user, projectInfoLoaded: true, permissionUserLoaded: true, ...data }, { storage: { checkba_user: user }, ...env })
    w.vm.$.ctx.loadProjectMembers = () => memberLoader(() => { reads++; return reply() }).call(w.vm)
    let done = false
    w.vm.recheckOverviewAccess().then(() => { done = true })
    await settle()
    return { w, done: () => done }
  }
  assert.ok((await run({ project: { id: 3, userId: 7 } })).done()); unmount()
  assert.equal(reads, 0)
  assert.ok((await run({}, async () => ({ data: [{ userId: 7, role: 'CLIENT' }] }))).done()); unmount()
  assert.ok((await run({}, async () => { throw Object.assign(new Error('no'), { code: 1 }) })).done()); unmount()
  const hung = await run({}, () => new Promise(() => {}))
  assert.equal(hung.done(), false)
  ctx.mock.timers.tick(15000); await settle()
  assert.ok(hung.done())
  assert.equal(reads, 3)
  ctx.mock.timers.reset()
  assert.match(PAGE, /<ProjectHomePane[\s\S]{0,500}:recheck-access="recheckOverviewAccess"/)
  assert.match(PAGE, /<ProjectNextPane[\s\S]{0,700}:recheck-access="recheckOverviewAccess"/)
  assert.equal(readFileSync(new URL('../../src/pages/project-home/project-home.vue', import.meta.url), 'utf8').split(':recheck-access="loadAccess"').length - 1, 2)
})

test('整条路径（真宿主 + 真主列）：非主人的律师点「标为完成」时名单被拒——主列换成客户首屏，一个写请求都没有；仍是律师就照常完成', async () => {
  const user = { id: 7, role: 'USER' }
  for (const [role, reply] of [['client', async () => { throw Object.assign(new Error('no'), { code: 1 }) }], ['lawyer', async () => ({ data: [{ userId: 7, role: 'PARTICIPANT' }] })]]) {
    const written = []
    const write = (name) => async (...a) => { written.push(name); return { data: name === 'save' ? { fieldKey: 'nextStep', fieldValue: null } : { id: 9, projectId: 3, title: 'x', status: 'DONE', ...a[1] } } }
    const w = await workbench({ currentUser: user, ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true }, {
      storage: RECORD(), tasks: [], nextStep: '跟法官通个气', api: { saveProjectProfileField: write('save'), createTask: write('create'), updateTask: write('update'), deleteTask: write('delete') } })
    w.vm.$.ctx.loadProjectMembers = () => { w.vm.canWriteProject = false; return memberLoader(async () => { const r = await reply(); w.vm.canWriteProject = true; return r }).call(w.vm) }
    w.el.querySelector('.next-complete').click()
    await settle(); await settle()
    if (role === 'client') {
      assert.deepEqual(written, [])
      assert.equal(w.text(), '选择文件开始工作')
    } else assert.ok(written.includes('save'))
    unmount()
  }
})

// ---- 只凭记录先画、主角是任务、又有手填的下一步：给它留位 ----
const SEVERAL = (n) => [TASKS[0], ...Array.from({ length: n }, (_, i) => ({ id: 10 + i, projectId: 3, title: '事项' + i, dueDate: day(i < 1 ? 1 : 3 + i), status: 'OPEN' }))]
const layout = (w) => ({
  blocks: [...w.el.querySelectorAll('.next-column > *')].map((el) => el.className.split(' ').at(-1)),
  rows: [...w.el.querySelectorAll('.next-row')].map((r) => (r.dataset.rowKey || r.querySelector('.next-row-title').textContent)),
  toggle: w.el.querySelector('.next-tasks .next-view-all')?.textContent,
  title: w.el.querySelector('.next-tasks .next-group-title').textContent,
})

for (const [what, n] of [['没超过上限', 2], ['超过上限，第 5 行留给它', 7]]) {
  test(`手填的下一步先占一个空行（${what}）：确认前没有它的文字，确认后原位换成它，其余一行都不动`, async () => {
    const w = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH, conversations: [], tasks: SEVERAL(n) })
    const slot = w.el.querySelector('[data-row-key="next"]')
    assert.ok(slot)
    assert.ok(['next-row', 'next-task-row', 'is-reserved'].every((c) => slot.classList.contains(c)), '与真实行同一个行类，高度由它定')
    assert.equal(slot.getAttribute('aria-hidden'), 'true')
    assert.equal(slot.children.length, 0, '没有勾选圈、按钮、文字')
    assert.equal(slot.textContent.trim(), '')
    assert.doesNotMatch(w.el.innerHTML, /跟法官/)
    const before = layout(w), nodes = [...w.el.querySelectorAll('.next-row')]
    assert.deepEqual(before.rows, n === 2 ? ['task-10', 'next', 'task-11', '底稿.docx'] : ['task-10', 'next', 'task-11', 'task-12', 'task-13', '底稿.docx'])
    assert.equal(before.toggle, n === 2 ? undefined : '查看全部（8）', '数字已经算上它')
    const moved = [] // 只看原来那批行；TransitionGroup 会临时插一个克隆来探测样式，不算
    const real = nodes.map((el) => el.outerHTML)
    new window.MutationObserver((list) => { for (const m of list) if (m.type === 'childList' && [...m.addedNodes, ...m.removedNodes].some((x) => nodes.includes(x))) moved.push(m) }).observe(w.el, { childList: true, subtree: true })
    Object.assign(w.vm, { ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true })
    await settle()
    assert.deepEqual(layout(w), before)
    assert.deepEqual([...w.el.querySelectorAll('.next-row')], nodes, '同一批元素，没有重建')
    assert.equal(moved.length, 0)
    nodes.forEach((el, i) => { if (el !== slot) assert.equal(el.outerHTML, real[i]) })
    assert.equal(slot.querySelector('.next-row-title').textContent, '跟法官通个气')
    assert.ok(slot.querySelector('.next-check'))
    assert.equal(slot.getAttribute('aria-hidden'), null)
    assert.ok(slot.classList.contains('is-revealed') && !slot.classList.contains('is-reserved'))
  })
}

test('手填的下一步被急事挤到第 5 行时，占位也在第 5 行', async () => {
  const urgent = Array.from({ length: 7 }, (_, i) => ({ id: i + 1, projectId: 3, title: 'T' + i, dueDate: day(i - 9), status: 'OPEN' }))
  const w = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH, tasks: urgent })
  assert.deepEqual(layout(w).rows.slice(0, 5), ['task-2', 'task-3', 'task-4', 'task-5', 'next'])
  assert.ok(w.el.querySelector('[data-row-key="next"]').classList.contains('is-reserved'))
})

test('占着位、结果确认是客户：没有占位也没有下一步；没有手填下一步、或一开始就确定是律师的，不占位', async () => {
  const w = await workbench({ currentUser: { id: 7, role: 'USER' }, leftPaneKey: 'home' }, { storage: RECORD(), ...RICH })
  assert.ok(w.el.querySelector('.is-reserved'))
  Object.assign(w.vm, { ...OTHERS, projectMembersFailed: true })
  await settle()
  assert.match(w.text(), /核对签收单/)
  assert.equal(w.el.querySelector('.is-reserved, .is-revealed, [data-row-key="next"]'), null)
  assert.doesNotMatch(w.el.innerHTML, /跟法官/)
  unmount()
  const none = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH, nextStep: '' })
  assert.equal(none.el.querySelector('[data-row-key="next"]'), null)
  unmount()
  const local = await workbench({ currentUser: { id: 7, role: 'USER' } }, { desktop: true, ...RICH })
  const row = local.el.querySelector('[data-row-key="next"]')
  assert.match(row.textContent, /跟法官通个气/)
  assert.ok(!row.classList.contains('is-reserved') && !row.classList.contains('is-revealed'))
})

test('样式源码检查（不是真排版）——占位行与真实行同高：行高由 .next-row 定，占位不改高度；行内内容的最小高度与它一致', () => {
  const css = readFileSync(new URL('../../src/components/project-home/project-next-pane.scss', import.meta.url), 'utf8')
  const rule = (sel) => css.match(new RegExp('\\n' + sel.replace(/[\\^$.*+?()[\]{}|>]/g, '\\$&') + ' \\{([^}]*)\\}'))[1]
  assert.match(rule('.next-row'), /min-height: 36px/)
  assert.match(rule('.next-row-main'), /min-height: 36px/)
  assert.equal(rule('.next-row.is-reserved').trim(), 'pointer-events: none;')
})

test('留的位都用得上：任务多少条、收起还是展开，确认前后的行与「查看全部」逐项相同；它该当主角时整列不画，也就没有空位', async () => {
  const user = { id: 7, role: 'USER' }
  const confirm = { ...OTHERS, localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, canWriteProject: true }
  const urgent = (n) => Array.from({ length: n }, (_, i) => ({ id: i + 1, projectId: 3, title: 'T' + i, dueDate: day(i - 9), status: 'OPEN' }))
  for (const tasks of [...[0, 1, 3, 4, 5, 6, 8].map(SEVERAL), ...[2, 5, 6, 7, 8].map(urgent)]) {
    for (const act of [null, '.next-tasks .next-view-all', '.next-hero-peers']) {
      const w = await workbench({ currentUser: user }, { storage: RECORD(), ...RICH, conversations: [], tasks })
      const button = act && w.el.querySelector(act)
      if (act && !button) { unmount(); continue }
      if (button) { button.click(); await settle() }
      const before = layout(w)
      assert.equal(w.el.querySelectorAll('.is-reserved').length, 1)
      Object.assign(w.vm, confirm); await settle()
      assert.deepEqual(layout(w), before, `${tasks.length} 条 ${act}`)
      assert.equal(w.el.querySelectorAll('.is-reserved').length, 0)
      assert.match(w.el.querySelector('[data-row-key="next"]').textContent, /跟法官/)
      unmount()
    }
  }
  const hero = await workbench({ currentUser: user }, { storage: RECORD(), ...RICH, tasks: [TASKS[1]] })
  assert.equal(hero.text(), '')
  assert.equal(hero.el.querySelector('.is-reserved'), null)
})

test('占着位时名单一直没结论，15 秒到了整页一起换成客户版：客户首屏或客户版概览里都没有空行', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout'] })
  for (const leftPaneKey of ['files', 'home']) {
    const w = await workbench({ currentUser: { id: 7, role: 'USER' }, leftPaneKey }, { storage: RECORD(), ...RICH })
    const seen = []
    new window.MutationObserver(() => seen.push([!!w.el.querySelector('.is-reserved'), !!w.el.querySelector('.next-hero')])).observe(w.el, { childList: true, subtree: true, attributes: true })
    w.vm.armIdentityDeadline()
    ctx.mock.timers.tick(14900); await settle()
    assert.ok(w.el.querySelector('.is-reserved'))
    ctx.mock.timers.tick(100); await settle()
    assert.equal(w.el.querySelector('.is-reserved, [data-row-key="next"]'), null)
    if (leftPaneKey === 'files') assert.equal(w.text(), '选择文件开始工作')
    else assert.match(w.text(), /^任务.*核对签收单/)
    assert.ok(seen.every(([slot, hero]) => !slot || hero), '没有主角已经撤了、空行还在的一刻')
    unmount()
  }
  ctx.mock.timers.reset()
})

test('空位对读屏和键盘不可见：aria-hidden、没有可聚焦的东西、点不了；列表没有报条数的语义，「撤销后焦点」也不会落进去', async () => {
  const w = await workbench({ currentUser: { id: 7, role: 'USER' } }, { storage: RECORD(), ...RICH, tasks: SEVERAL(2) })
  const slot = w.el.querySelector('.is-reserved')
  assert.equal(slot.getAttribute('aria-hidden'), 'true')
  assert.equal(slot.querySelectorAll('*').length, 0)
  for (const a of ['tabindex', 'role', 'title', 'aria-label']) assert.equal(slot.getAttribute(a), null, a)
  assert.equal(w.el.querySelectorAll('.next-tasks [role=list], .next-tasks [role=listitem], .next-tasks [aria-live], .next-tasks [aria-setsize], .next-tasks [aria-rowcount], .next-tasks ul, .next-tasks ol').length, 0)
  const sent = w.app.calls.length
  slot.click(); await settle()
  assert.equal(w.app.calls.length, sent)
  assert.ok([...w.el.querySelectorAll('button')].every((b) => !slot.contains(b)))
})
