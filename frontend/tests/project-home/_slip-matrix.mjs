// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览：全部写入口 × 全部误触方式 × 网络情况（dev-board#2641）。真组件 + 真 store，只假网络与时钟。
// 每个组合只看一件事：最后存下来的数据，等于第一下有意操作表达的那一个变化。
import { after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { profileServer } from './_profile-server.mjs'
import { cleanup, i18nLikeProduct, loadApp, t, Vue } from './_overview-mount.mjs'

/** 让已经到点的事都办完。比夹具里的 settle 轻：这里要跑几千遍 */
export const settle = async () => { for (let i = 0; i < 4; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }

afterEach(cleanup)
let combos = 0
export const count = () => { combos++ }
after(() => combos && console.log(`误触矩阵：共 ${combos} 个组合`))

export const DAY = 86400000
/** 这里的「今天」。任务的截止日与 person() 的假时钟都从它算：用真实日期的话，过几天「今天 / 明天」那几条就不再是今天明天 */
const NOW = new Date(2026, 11, 23, 10, 0, 0).getTime()
export const dateKey = (n) => { const d = new Date(NOW + n * DAY); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` }

/**
 * 网络。读一律 20 毫秒；写按 net：
 *   0 / 300 / 2000  正常，等这么久
 *   fail            第一次写没到服务端，之后正常
 *   4010            第一次写时登录过期：先清会话、通知各处，再报错，随后去登录页（services/api.js 的真实次序）。看结果之前由同一个人重新登录、再进这份案卷
 *   lostN           第 N 次写已经落库、回包丢了，其余正常
 *   late1           第一次写已经落库、20 秒后才回来（15 秒按失败算）
 *   old404 / old405 旧服务器：没有完成 / 撤销的接口，也不比对原值
 *   changed         第一次写到之前，同事改了下一步与客户
 *   forbidden       他已经被改成客户：写一律拒绝，成员名单也不给
 */
export const NETS = ['0', '300', '2000', 'fail', '4010', 'lost1', 'lost2', 'lost3', 'late1', 'old404', 'old405', 'changed', 'forbidden']
export const OK_NETS = ['0', '300', '2000', 'old404', 'old405']
export const COLLEAGUE = '同事写的'
/** 身份名单：ok 正常 | fail 断网 | hang 不回来 | refuse 后端不给（他是客户了） */
export function world({ tasks = [], fields = {}, net = '0', source = {} }) {
  const db = { tasks: tasks.map((t) => ({ status: 'OPEN', projectId: 3, ...t })), fields: { ...fields }, source: { openedAt: 'default', ...source }, nextId: 900, writes: [], sent: [], reads: 0, profileFails: false, members: 'ok' }
  const server = profileServer(db)
  const w = { db, setNet(value) { db.net = value; db.old = value.startsWith('old') ? Number(value.slice(3)) : 0; db.denied = value === 'forbidden'; if (db.denied) db.members = 'refuse'; db.writes.length = 0; db.sent.length = 0 } }
  w.setNet(net)
  const wait = (ms) => new Promise((r) => setTimeout(r, ms))
  const write = async (name, apply) => {
    const { net } = db
    const n = db.writes.push(name)
    await wait(/^(0|300|2000)$/.test(net) ? Number(net) : 100)
    if (n === 1 && net === 'fail') throw new Error('network')
    if (net === 'down') throw new Error('network') // 本机服务断开：每一次都不通，直到 setNet 换掉
    if (n === 1 && net === '4010') { w.expire(); throw Object.assign(new Error('请先登录'), { code: 4010 }) }
    if (n === 1 && net === 'changed') for (const k of ['nextStep', 'client']) { db.fields[k] = COLLEAGUE; db.source[k] = 'user' }
    const reply = apply()
    if (net === 'lost' + n) throw new Error('timeout')
    if (net === 'late1' && n === 1) await wait(20000)
    return reply
  }
  const read = async (get) => { db.reads++; await wait(20); return get() }
  const missing = () => { throw Object.assign(new Error('任务不存在'), { code: 1 }) }
  const allowed = () => { if (db.denied) throw Object.assign(new Error('无权修改该项目'), { code: 1, reason: 'FORBIDDEN' }) }
  const members = (reply) => read(() => {
    if (db.members === 'fail') throw new Error('network')
    if (db.members === 'refuse') throw Object.assign(new Error('无权访问该项目'), { code: 1 })
    return db.members === 'hang' ? new Promise(() => {}) : reply()
  })
  w.api = {
    getProjectProfile: () => read(() => { if (db.profileFails) throw new Error('network'); return { data: { fields: server.fields() } } }),
    getProjectTasks: (pid) => read(() => ({ data: { tasks: db.tasks.filter((t) => t.projectId === pid).map((t) => ({ ...t })) } })),
    getProjectFiles: () => read(() => [{ id: 1, name: 'a.docx', fileType: 'docx', parentId: null, isFolder: false, updatedAt: '2026-12-11T10:00:00' }]),
    getProjectConversations: () => read(() => ({ data: { conversations: [] } })),
    getProjectOverviewStats: () => read(() => ({ data: {} })),
    getVersionTimeline: () => read(() => ({ data: { versions: [] } })),
    getProjectMembers: () => members(() => ({ code: 0, data: [{ userId: 7, role: 'PARTICIPANT' }] })),
    getMyProjects: () => members(() => [{ id: 3, name: '案卷', myRole: 'PARTICIPANT' }]),
    saveProjectProfileField: (pid, k, v, expected) => { db.sent.push([k, v, expected]); return write('save:' + k, () => server.put(k, v, expected)) },
    completeProjectNextStep: (pid, body) => { db.sent.push(['complete', body.taskUid]); return write('complete', () => server.complete(body)) },
    restoreProjectNextStep: (pid, body) => write('restore', () => server.restore(body)),
    updateTask: (id, patch) => write('update:' + (patch.status || ''), () => { allowed(); const t = db.tasks.find((x) => x.id === id) || missing(); Object.assign(t, patch); return { data: { ...t } } }),
  }
  return w
}

// ---- 两个真宿主 ----
const require = createRequire(import.meta.url)
const { parse } = require('@vue/compiler-sfc')
const PAGE = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const page = parse(PAGE).descriptor.template.content
const between = (from, to) => page.slice(page.indexOf(from), page.indexOf(to, page.indexOf(from)))
const CENTER = between('<view v-if="overviewCenter" class="project-next-host">', '<!-- 初始空状态')
const LEFT_PANE = (between('<ProjectHomePane', '/>') + '/>').replace(/v-else-if="[^"]*"/, 'v-if="overviewHomeOpen"')
const bodyOf = (from) => { const i = PAGE.indexOf(from); return PAGE.slice(i, PAGE.indexOf('\n    },', i) + 7) }
const canWriteProject = new Function(`return ({${bodyOf('    canWriteProject() {')}}).canWriteProject`)()
const membersMethod = (api) => new Function('getProjectMembers', 'getCloudMembers', 'mergeMembers', 'console', `return ({${bodyOf('    async loadProjectMembers() {')}}).loadProjectMembers`)(
  api.getProjectMembers, async () => ({ data: {} }), (a) => a, { error() {}, warn() {} })
const LAWYER = { id: 7, role: 'USER' }

/** 工作台：中栏与左栏那两段真模板 + projectOverviewPane.js + 页面里真的 loadProjectMembers / canWriteProject。他不是项目主人，身份要靠名单 */
function workbench(app, w, on) {
  const mod = app.load('pages/project-overview/projectOverviewPane.js')
  const el = document.createElement('div'); document.body.append(el)
  const instance = Vue.createApp({
    components: { ProjectNextPane: app.load('components/project-home/ProjectNextPane.vue').default, ProjectHomePane: app.load('components/project-home/ProjectHomePane.vue').default },
    template: `<div>${LEFT_PANE}${CENTER}</div>`,
    data: () => ({
      ...mod.projectOverviewPaneData(), projectId: 3, project: { id: 3, userId: 1 }, hasNamedProject: true, projectInfoLoaded: true, splitMode: false, leftFiles: [], isChatMode: false, chatCanvasVisible: false,
      leftPaneKey: 'home', sidebarCollapsed: false, isClientView: false, currentUser: LAWYER, permissionUserLoaded: true, permissionUserSettled: true, localMode: false, tabsRestored: true,
      localProjectMembers: [{ userId: 7, role: 'PARTICIPANT' }], localProjectMembersLoaded: true, localProjectMembersProjectId: 3, projectMembers: [], projectClientCount: 0,
      collabLinked: false, collabCloud: null, collabMemberBlocked: false, showAiPanel: false, rightPaneKey: 'ai', currentConversationId: null, chatHistoryList: [], loadingHistory: false, taskDialog: { visible: false },
    }),
    computed: { ...mod.projectOverviewPaneComputed, canWriteProject },
    methods: { ...mod.projectOverviewPaneMethods, loadProjectMembers: membersMethod(w.api), openTaskDialog() { this.taskDialog = { visible: true } }, async loadRealUserInfo() {}, toggleLeftPane() {}, onTaskOpenFile() {}, openConversationInPanel() {} },
    watch: { overviewAccessToRemember(s) { this.rememberOverviewAccess(s) } },
    created() { this.recallOverviewAccess() },
    mounted() { this.registerOverviewTree() },
    beforeUnmount() { this._collabDisposed = true; this.unregisterOverviewTree() },
  })
  const vm = start(instance, el)
  Vue.watch(() => vm.taskDialog.visible, on.dialog, { flush: 'sync' })
  return {
    vm, el, home: () => vm.$refs.projectHome, next: () => vm.$refs.projectNext,
    closeDialog: () => { vm.taskDialog = { visible: false } },
    closeLeft: () => { vm.leftPaneKey = 'files' }, openLeft: () => { vm.leftPaneKey = 'home' },
    foreground: () => { vm.loadProjectMembers(); vm.refreshProjectOverview() },
    unmount: () => { instance.unmount(); el.remove() },
  }
}

/** 直链页：整个 project-home.vue，只把公共弹窗画成空的 */
function homePage(app, w, on) {
  const el = document.createElement('div'); document.body.append(el)
  const component = app.load('pages/project-home/project-home.vue').default
  const instance = Vue.createApp(component)
  const vm = start(instance, el)
  component.onLoad.call(vm, { id: '3' })
  component.onShow.call(vm)
  Vue.watch(() => vm.dialog.visible, on.dialog, { flush: 'sync' })
  return {
    vm, el, home: () => vm.$refs.pane, next: () => vm.$refs.next,
    closeDialog: () => { vm.dialog = { visible: false, task: null } },
    foreground: () => component.onShow.call(vm),
    unmount: () => { instance.unmount(); el.remove() },
  }
}
function start(instance, el) {
  instance.mixin(i18nLikeProduct)
  instance.config.globalProperties.$i18n = { locale: 'zh-CN' }
  instance.config.globalProperties.$te = (key) => t(key) !== key
  instance.config.compilerOptions.isCustomElement = (tag) => ['view', 'text'].includes(tag)
  instance.config.warnHandler = (msg) => { if (/Failed to resolve|not defined|Invalid prop/.test(msg)) throw new Error(msg) }
  return instance.mount(el)
}
const HOSTS = { workbench, homePage }

/** 一个会按键、会点鼠标的人。时间只由他推着走。 */
export async function person(ctx, w, { host = 'workbench', storage: seed = {}, backend } = {}) {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: NOW })
  // seed：上一次运行留在本机的存储（同一台电脑重开应用）。backend：桌面壳的本机服务健康信号
  const storage = { checkba_user: LAWYER, ...seed }
  const app = loadApp({ host: backend ? { backend } : {}, api: w.api, real: ['components/AwdSelect.vue', 'components/AwdInlineError.vue'], blank: ['components/calendar/TaskDialog.vue', 'components/TabsPlusMenu.vue', 'components/AwdDatePicker.vue'], fake: { 'utils/recentProjects.js': { recordProjectVisit() {} } } })
  Object.assign(globalThis.uni, { getStorageSync: (k) => storage[k] ?? '', setStorageSync: (k, v) => { storage[k] = v }, removeStorageSync: (k) => { delete storage[k] } })
  let away = false
  w.expire = () => { app.expireSession(); setTimeout(() => { if (!away) { away = true; at.unmount() } }, 0) }
  const dialogSaves = []
  /** 宿主的任务弹窗：一开就聚焦标题框，标题框里的回车是保存整张表单 */
  const box = document.createElement('textarea')
  box.addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.shiftKey && !e.defaultPrevented) dialogSaves.push(1) })
  const on = { dialog: (visible) => { if (visible) { document.body.append(box); box.focus() } else box.remove() } }
  let at = HOSTS[host](app, w, on)
  const side = (get) => ({ vm: get, $: (s) => { const pane = get(); return pane ? pane.$el.parentNode && find(pane.$el, s) : null }, $$: (s) => [...get().$el.querySelectorAll(s)] })
  const find = (el, s) => (el.matches(s) ? el : el.querySelector(s))
  const home = side(() => at.home()), next = side(() => at.next())
  const dialog = { close: () => at.closeDialog() }
  const autofocused = new WeakSet()
  const me = {
    app, home, next, dialog, dialogSaves, db: w.db, setNet: w.setNet, storage,
    get host() { return at },
    header: () => home.vm()?.$refs.profileHeader,
    writes: () => app.load('components/project-home/profileWrites.js'),
    /** 离开页面；enter() 再进同一案卷（同一个应用，内存还在） */
    leavePage() { away = true; at.unmount() },
    enter() { away = false; at = HOSTS[host](app, w, on) },
    /** 在登录页登录，再进这份案卷 */
    async login(user = LAWYER) { if (!away) me.leavePage(); storage.checkba_user = user; app.changeSession(); me.enter(); await me.pass(1500) },
    /** 同一个标签页里换成另一个人登录 */
    switchTo(user) { storage.checkba_user = user; app.changeSession() },
    get signedOut() { return !storage.checkba_user },
    $: (s) => next.$(s) || home.$(s),
    async pass(ms, stride = 50) {
      for (let left = ms; left > 0;) {
        const step = Math.min(left, stride)
        ctx.mock.timers.tick(step); left -= step
        await settle(); me.autofocus()
      }
    },
    /** uni 的 input 靠 :focus 自己聚焦 */
    autofocus() {
      const input = home.$('input.profile-field-input')
      if (!input || autofocused.has(input)) return
      autofocused.add(input)
      if (me.header().takeFocus) window.HTMLElement.prototype.focus.call(input)
    },
    async down(key, repeat = false) {
      const at = document.activeElement
      const e = new window.KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, repeat })
      at.dispatchEvent(e)
      if (e.defaultPrevented) { await settle(); me.autofocus(); return }
      if (at.tagName === 'BUTTON' && key === 'Enter') at.click()
      else if (['INPUT', 'TEXTAREA'].includes(at.tagName) && key === ' ') me.typeInto(at, at.value + ' ')
      await settle(); me.autofocus()
      return at
    },
    async up(key, from) {
      const at = document.activeElement
      at.dispatchEvent(new window.KeyboardEvent('keyup', { key, bubbles: true }))
      if (key === ' ' && at === from && at.tagName === 'BUTTON') at.click() // 按钮上的空格松开才算
      await settle(); me.autofocus()
    },
    async press(key) { await me.up(key, await me.down(key)) },
    async hold(key, ms) {
      const from = await me.down(key)
      await me.pass(500)
      for (let t = 500; t < ms; t += 50) { await me.down(key, true); await me.pass(50) }
      await me.up(key, from)
    },
    async click(el) {
      const target = el.closest('button, input, textarea, [tabindex]')
      if (document.activeElement !== target) document.activeElement?.blur?.()
      await settle()
      if (!el.isConnected) return
      if (target) window.HTMLElement.prototype.focus.call(target)
      el.dispatchEvent(new window.MouseEvent('click', { bubbles: true, cancelable: true, detail: 1 }))
      await settle(); me.autofocus()
    },
    typeInto(box, value) { box.value = value; box.dispatchEvent(new window.Event('input', { bubbles: true })) },
    field: (key) => home.$(`[data-field="${key}"]`),
    input: () => home.$('.profile-field-input'),
    async edit(key) {
      if (!me.header().editing) await me.click(home.$('.profile-edit-btn'))
      await me.pass(1300)
      if (!me.field(key)) return
      await me.click(me.field(key)); await me.pass(1300)
    },
    /** 他写的字还看得见（框里、或再打开那一格时还给他） */
    holds: (key, value) => {
      const header = me.header()
      return !!(header && header.editingKey === key && header.draft === value) || me.writes().peekDraft(3, key)?.value === value
    },
    end() { box.remove(); if (!away) at.unmount(); ctx.mock.timers.reset() },
  }
  await me.pass(1500)
  return me
}

/** 页面上此刻每一个会写数据的按钮：双击的第二下可能落在其中任何一个上 */
export const WRITERS = ['.next-complete', '.next-undo-btn', '.next-task-row:nth-child(1) .next-check', '.next-task-row:nth-child(2) .next-check', '.next-task-row:last-child .next-check']
/** 第一下之后的误触。by：第一下用什么；run：接下来的动作 */
/** 左栏的第二下只会落在左栏里原来那个位置上：换成了选择框、遮罩、别的字段行，或「收起」 */
export const LEFT_SPOTS = ['.awd-select-mask', '.awd-select-trigger', '.profile-field-input', '.profile-field:nth-child(1) .is-editable', '.profile-field:nth-child(3) .is-editable', '.profile-field:nth-child(5) .is-editable', '.profile-done-btn', '.profile-edit-btn']
export const slipsOn = (spots) => [
  { name: '单次', by: 'key', run: async () => {} },
  { name: '单次', by: 'mouse', run: async () => {} },
  ...[50, 150, 400, 700, 1000].flatMap((gap) => ['Enter', ' '].map((key) => ({ name: `键盘连按两下 ${key === ' ' ? '空格' : '回车'} ${gap}ms`, by: 'key', key, run: async (me) => { await me.pass(gap); await me.press(key) } }))),
  ...[1500, 3000].map((ms) => ({ name: `按住 ${ms}ms`, by: 'hold', ms, run: async () => {} })),
  ...[80, 300].flatMap((gap) => spots.map((s) => ({ name: `鼠标双击 ${gap}ms 第二下落在 ${s}`, by: 'mouse', run: async (me) => { await me.pass(gap); const el = me.$(s); if (el) await me.click(el) } }))),
  ...[80, 300, 700].map((gap) => ({ name: `鼠标后接回车 ${gap}ms`, by: 'mouse', run: async (me) => { await me.pass(gap); await me.press('Enter') } })),
  ...[80, 300].flatMap((gap) => spots.slice(0, 3).map((s) => ({ name: `键盘后接鼠标 ${gap}ms 落在 ${s}`, by: 'key', run: async (me) => { await me.pass(gap); const el = me.$(s); if (el) await me.click(el) } }))),
]
export const SLIPS = slipsOn(WRITERS), LEFT = slipsOn(LEFT_SPOTS)
export async function first(me, slip, target) {
  if (slip.by === 'mouse') return me.click(target())
  window.HTMLElement.prototype.focus.call(target())
  await settle()
  return slip.by === 'hold' ? me.hold('Enter', slip.ms) : me.press(slip.key || 'Enter')
}

export const TASKS = () => [0, 1, 2, 3].map((n) => ({ id: n + 1, title: 'T' + n, dueDate: dateKey(n) }))
export const LATER = () => [6, 7].map((n) => ({ id: n, title: 'L' + n, dueDate: dateKey(n) }))
export const FILLED = { client: '甲', counterparty: '乙', matterType: '公司治理', openedAt: '2026-12-01', nextStep: '' }
export const done = (db) => db.tasks.filter((t) => t.status === 'DONE').map((t) => t.id)
export const snapshot = (db) => JSON.stringify([db.tasks.map((t) => [t.id, t.status, t.title]), db.fields, db.source])

/** 跑一组：setup 把页面摆好；act 是第一下；ok 判最后的数据。失败时说清是哪个组合。 */
export async function matrix(ctx, { name, seed, props, setup = async () => {}, act, ok, nets = NETS, slips = SLIPS }) {
  const bad = []
  for (const net of nets) {
    for (const slip of slips) {
      combos++
      const w = world({ ...seed(), net: '0' })
      const me = await person(ctx, w, props)
      let why = ''
      try {
        await setup(me)
        w.setNet(net)
        const before = snapshot(w.db)
        await act(me, slip)
        await slip.run(me)
        await me.pass({ 2000: 9500, late1: 24000 }[net] || 3500, net === 'late1' ? 1000 : 250)
        if (me.signedOut) await me.login()
        why = ok({ db: w.db, me, before, net })
      } catch (e) { why = 'threw: ' + e.stack.split('\n').slice(0, 3).join(' ') }
      if (why) bad.push(`${name}｜网络 ${net}｜${slip.name}：${why}`)
      me.end()
    }
  }
  assert.equal(bad.length, 0, `${bad.length} 个组合不对：\n` + bad.slice(0, 25).join('\n'))
}
export const same = (a, b, what) => (JSON.stringify(a) === JSON.stringify(b) ? '' : `${what} 应为 ${JSON.stringify(b)}，实为 ${JSON.stringify(a)}`)
/** 失败时允许原样没动；其余必须正好变成 want */
export const either = (net, got, want, untouched, what) => (['fail', '4010', 'forbidden'].includes(net) && JSON.stringify(got) === JSON.stringify(untouched) ? '' : same(got, want, what))

export const quiet = async (run) => { const { warn, error } = console; console.warn = console.error = () => {}; try { await run() } finally { Object.assign(console, { warn, error }) } }
export const table = (name, spec) => test('误触矩阵：' + name, (ctx) => quiet(() => matrix(ctx, { name, ...spec })))

export const untouched = ({ db, before, me }) => (snapshot(db) !== before ? '数据变了：' + db.writes.join() : db.writes.length ? '发了写请求：' + db.writes.join() : me.dialogSaves.length ? '弹窗存了一遍' : '')
export const EIGHT = () => Array.from({ length: 8 }, (_, i) => ({ id: i + 1, title: 'T' + i, dueDate: dateKey(5 + i) }))
export const LEFT_NETS = ['0', '300', '2000', 'fail', '4010', 'lost1', 'late1', 'old404', 'changed', 'forbidden']
export const blur = async () => { document.activeElement.blur(); await settle() }
