// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览：全部写入口 × 全部误触方式 × 网络情况（dev-board#2641）。真组件 + 真 store，只假网络与时钟。
// 每个组合只看一件事：最后存下来的数据，等于第一下有意操作表达的那一个变化。
import { after, afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { cleanup, loadApp, mount, Vue } from './_overview-mount.mjs'

/** 让已经到点的事都办完。比夹具里的 settle 轻：这里要跑几千遍 */
export const settle = async () => { for (let i = 0; i < 4; i++) { await new Promise((r) => setImmediate(r)); await Vue.nextTick() } }

afterEach(cleanup)
let combos = 0
export const count = () => { combos++ }
after(() => console.log(`误触矩阵：共 ${combos} 个组合`))

export const DAY = 86400000
export const dateKey = (n) => { const d = new Date(Date.now() + n * DAY); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` }
export const FIELDS = ['client', 'matterType', 'openedAt', 'nextStep', 'counterparty']

/**
 * 网络。读一律 20 毫秒；写按 net：
 *   0 / 300 / 2000  正常，等这么久
 *   fail            第一次写没到服务端，之后正常
 *   lostN           第 N 次写已经落库、回包丢了，其余正常
 */
export const NETS = ['0', '300', '2000', 'fail', 'lost1', 'lost2', 'lost3']
export function world({ tasks = [], fields = {}, net = '0', source = {} }) {
  const db = { tasks: tasks.map((t) => ({ status: 'OPEN', projectId: 3, ...t })), fields: { ...fields }, source: { openedAt: 'default', ...source }, nextId: 900, writes: [], profileFails: false, net }
  const wait = (ms) => new Promise((r) => setTimeout(r, ms))
  const write = async (name, apply) => {
    const n = db.writes.push(name)
    await wait(/^\d+$/.test(db.net) ? Number(db.net) : 100)
    if (db.net === 'fail' && n === 1) throw new Error('network')
    const reply = apply()
    if (db.net === 'lost' + n) throw new Error('timeout')
    return reply
  }
  const read = async (get) => { await wait(20); return get() }
  const missing = () => { throw Object.assign(new Error('任务不存在'), { code: 1 }) }
  const api = {
    getProjectProfile: () => read(() => { if (db.profileFails) throw new Error('network'); return { data: { fields: FIELDS.map((k) => ({ fieldKey: k, label: k, fieldValue: db.fields[k] || null, source: db.source[k] || 'user' })) } } }),
    getProjectTasks: (pid) => read(() => ({ data: { tasks: db.tasks.filter((t) => t.projectId === pid).map((t) => ({ ...t })) } })),
    getProjectFiles: () => read(() => [{ id: 1, name: 'a.docx', fileType: 'docx', parentId: null, isFolder: false, updatedAt: '2026-12-11T10:00:00' }]),
    getProjectConversations: () => read(() => ({ data: { conversations: [] } })),
    getProjectOverviewStats: () => read(() => ({ data: {} })),
    getVersionTimeline: () => read(() => ({ data: { versions: [] } })),
    saveProjectProfileField: (pid, k, v) => write('save:' + k, () => { const value = String(v || '').trim(); db.fields[k] = value; db.source[k] = 'user'; return { data: { fieldKey: k, fieldValue: value || null, source: 'user' } } }),
    createTask: (body) => write('create', () => { const { origin, ...rest } = body; const t = { id: db.nextId++, status: 'OPEN', source: origin || 'user', ...rest }; db.tasks.push(t); return { data: { ...t } } }),
    updateTask: (id, patch) => write('update:' + (patch.status || ''), () => { const t = db.tasks.find((x) => x.id === id) || missing(); Object.assign(t, patch); return { data: { ...t } } }),
    deleteTask: (id) => write('delete', () => { if (!db.tasks.some((t) => t.id === id)) missing(); db.tasks = db.tasks.filter((t) => t.id !== id); return {} }),
  }
  return { db, api }
}

/** 一个会按键、会点鼠标的人。时间只由他推着走。 */
export async function person(ctx, w, props = {}) {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: new Date(2026, 11, 23, 10, 0, 0).getTime() })
  const app = loadApp({ api: w.api, real: ['components/AwdSelect.vue', 'components/AwdInlineError.vue'] })
  const who = { projectId: 3, userId: 1, canEdit: true, isClient: false, accessReady: true }
  const dialogSaves = []
  let next
  const home = mount(app.load('components/project-home/ProjectHomePane.vue').default, { ...who })
  /** 宿主的任务弹窗：一开就聚焦标题框，标题框里的回车是保存整张表单 */
  const box = document.createElement('textarea')
  box.addEventListener('keydown', (e) => { if (e.key === 'Enter' && !e.shiftKey && !e.defaultPrevented) dialogSaves.push(1) })
  const dialog = {
    open: () => { document.body.append(box); box.focus(); next.state.dialogOpen = true },
    close: () => { box.remove(); next.state.dialogOpen = false },
  }
  next = mount(app.load('components/project-home/ProjectNextPane.vue').default, { ...who, hasClientMembers: false, ...props }, { 'open-task': () => dialog.open() })
  const autofocused = new WeakSet()
  const me = {
    app, home, next, dialog, dialogSaves, db: w.db,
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
      if (home.vm().$refs.profileHeader.takeFocus) window.HTMLElement.prototype.focus.call(input)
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
      if (!home.vm().$refs.profileHeader.editing) await me.click(home.$('.profile-edit-btn'))
      await me.pass(1300)
      if (!me.field(key)) return
      await me.click(me.field(key)); await me.pass(1300)
    },
    /** 他写的字还看得见（框里、或再打开那一格时还给他） */
    holds: (key, value) => {
      const header = home.vm().$refs.profileHeader
      return !!header && ((header.editingKey === key && header.draft === value) || header.kept[key]?.value === value)
    },
    end() { box.remove(); next.unmount(); home.unmount(); ctx.mock.timers.reset() },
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
        w.db.net = net; w.db.writes.length = 0
        const before = snapshot(w.db)
        await act(me, slip)
        await slip.run(me)
        await me.pass(Number(net) === 2000 ? 9500 : 3500, 250)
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
export const either = (net, got, want, untouched, what) => (net === 'fail' && JSON.stringify(got) === JSON.stringify(untouched) ? '' : same(got, want, what))

export const quiet = async (run) => { const { warn, error } = console; console.warn = console.error = () => {}; try { await run() } finally { Object.assign(console, { warn, error }) } }
export const table = (name, spec) => test('误触矩阵：' + name, (ctx) => quiet(() => matrix(ctx, { name, ...spec })))

export const untouched = ({ db, before, me }) => (snapshot(db) !== before ? '数据变了：' + db.writes.join() : db.writes.length ? '发了写请求：' + db.writes.join() : me.dialogSaves.length ? '弹窗存了一遍' : '')
export const EIGHT = () => Array.from({ length: 8 }, (_, i) => ({ id: i + 1, title: 'T' + i, dueDate: dateKey(5 + i) }))
export const LEFT_NETS = ['0', '300', '2000', 'fail', 'lost1']
