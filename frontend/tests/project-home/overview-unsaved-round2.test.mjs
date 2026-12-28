// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览各栏没存上的字（dev-board#2954）第二轮：旧草稿不被自动重放、多个窗口共用本机存储、本机存储写不进、
// 退出应用、离开等待上限、无权留下的字、菜单「关闭项目」。真 store，只假网络、时钟、本机存储与弹窗。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadApp, settle, t } from './_overview-mount.mjs'
import { FILLED, TASKS, blur, person, quiet, world } from './_slip-matrix.mjs'

const STORE = 'awd_profile_drafts_v1'
const label = (key) => t('projects.profileField.' + key)
const src = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')

/** 一台电脑上的本机存储：序列化保存，几个窗口（模块实例）共用一份 */
function disk(seed = {}) {
  const data = { checkba_user: { id: 7 }, ...seed }
  return {
    data,
    bind() {
      Object.assign(globalThis.uni, {
        getStorageSync: (k) => (k in data ? structuredClone(data[k]) : ''),
        setStorageSync: (k, v) => { data[k] = structuredClone(v) },
        removeStorageSync: (k) => { delete data[k] },
      })
    },
  }
}
/** 一个窗口：独立的模块实例，接在同一份本机存储上 */
function windowOn(d, api = {}) {
  const app = loadApp({ api })
  d.bind()
  return { app, writes: app.load('components/project-home/profileWrites.js') }
}
/** 弹窗：每次都按 choose 选；剪贴板按 copyOk 成败。用 setImmediate：夹具把 setTimeout 设成 unref，等它时测试会提前结束 */
function dialogs({ choose = true, copyOk = true } = {}) {
  const modals = [], copied = []
  globalThis.uni.showModal = (o) => { modals.push(o); setImmediate(() => (o.success || (() => {}))({ confirm: choose, cancel: !choose })) }
  globalThis.uni.setClipboardData = (o) => { copied.push(o.data); setImmediate(() => (copyOk ? o.success : o.fail || (() => {}))?.({})) }
  return { modals, copied }
}

// ---- F1：确认过的那次写入之前留下的草稿，基线已经变了，不许自动重放 ----

test('F1 离线留下的下一步（原值 A），别处已把 A 标为完成：转成冲突，重启后补存也不发请求', async () => {
  const d = disk()
  let current = 'A'
  const api = {
    saveProjectProfileField: async (p, k, v, e) => {
      if (current !== e && current !== v) throw Object.assign(new Error('changed'), { reason: 'PROFILE_CHANGED', data: { field: { fieldKey: k, fieldValue: current, source: 'user' } } })
      current = v
      return { data: { fieldKey: k, fieldValue: v, source: 'user' } }
    },
    completeProjectNextStep: async () => { current = null; return { data: { field: { fieldKey: 'nextStep', fieldValue: null, source: 'user' } } } },
  }
  const a = windowOn(d, api)
  a.writes.keepDraft(3, 'nextStep', { value: 'old offline draft', expected: 'A' })
  assert.equal((await a.writes.completeNextStep(3, 'A')).state, 'done')
  const kept = a.writes.peekDraft(3, 'nextStep')
  assert.equal(kept.value, 'old offline draft', '草稿不能丢')
  assert.equal(kept.expected, 'A', '草稿的原值不能被改成刚完成后的空值')
  assert.equal(kept.conflict, true, '要标成冲突，等他自己选')
  // 重启应用：新的模块实例，从本机存储读回来
  const b = windowOn(d, api)
  await b.writes.retryDrafts(3)
  assert.equal(current, null, '旧草稿被自动重放，覆盖了完成后的结果')
  assert.ok(!b.app.calls.some(([name]) => name === 'saveProjectProfileField'), '冲突的草稿不该自动发请求')
  assert.equal(b.writes.peekDraft(3, 'nextStep').conflict, true)
})

test('F1 在确认的那次写入之后、依赖它写下的字照常跟上原值', async () => {
  const d = disk()
  let done
  const api = { completeProjectNextStep: () => new Promise((r) => { done = () => r({ data: { field: { fieldKey: 'nextStep', fieldValue: null, source: 'user' } } }) }) }
  const a = windowOn(d, api)
  const run = a.writes.completeNextStep(3, 'A')
  await settle()
  a.writes.keepDraft(3, 'nextStep', { value: '新写的', expected: 'A' }) // 完成的请求还在路上时写下
  done(); await run
  const kept = a.writes.peekDraft(3, 'nextStep')
  assert.equal(kept.expected, null)
  assert.ok(!kept.conflict)
})

// ---- F2：两个窗口共用本机存储 ----

test('F2 两个窗口各留下一栏：两栏都在本机存储里', () => {
  const d = disk()
  const b = windowOn(d), c = windowOn(d)
  b.writes.peekDraft(3, 'client'); c.writes.peekDraft(3, 'client') // 两边都已经读过一次
  b.writes.keepDraft(3, 'client', { value: 'window B unsaved', expected: 'A' })
  c.writes.keepDraft(3, 'nextStep', { value: 'window C unsaved', expected: 'A' })
  const keys = (d.data[STORE] || []).map(([key]) => key.split('#')[0]).sort() // 键带窗口后缀（每个窗口各一条）
  assert.deepEqual(keys, ['7|3|client', '7|3|nextStep'])
  assert.equal(b.writes.peekDraft(3, 'nextStep').value, 'window C unsaved', '另一个窗口留下的这边读不到')
})

test('F2 一个窗口删掉的，另一个窗口写别的栏时不会写回来', () => {
  const d = disk()
  const b = windowOn(d), c = windowOn(d)
  b.writes.keepDraft(3, 'client', { value: '甲', expected: 'A' })
  c.writes.peekDraft(3, 'client')
  b.writes.takeDraft(3, 'client')
  c.writes.keepDraft(3, 'counterparty', { value: '乙', expected: null })
  assert.deepEqual((d.data[STORE] || []).map(([key]) => key.split('#')[0]), ['7|3|counterparty'])
  assert.equal(c.writes.peekDraft(3, 'client'), undefined)
})

// ---- F3：本机存储写不进 ----

test('F3 本机存储写入抛错：keepDraft 说没留下；离开时如实说没存好，可复制后离开', async () => {
  const d = disk()
  const a = windowOn(d)
  globalThis.uni.setStorageSync = () => { throw new Error('QuotaExceededError') }
  assert.equal(a.writes.keepDraft(4, 'client', { value: 'not on disk', expected: 'A' }), false, '写不进还说留下了')
  const { modals, copied } = dialogs({ choose: true })
  const ok = await a.writes.confirmLeaveWithDrafts(4)
  assert.equal(modals.length, 1)
  assert.equal(modals[0].title, t('projects.unsaved.leaveTitleNotKept'))
  assert.match(modals[0].content, new RegExp(label('client')))
  assert.doesNotMatch(modals[0].content, /留在这台电脑上/, '没留下还说留在这台电脑上')
  assert.equal(modals[0].confirmText, t('projects.unsaved.copyAndLeave'))
  assert.equal(copied.length, 1)
  assert.match(copied[0], /not on disk/)
  assert.equal(ok, true)
})

test('F3 写不进时选「留在这里」不走；复制失败也不走', async () => {
  const d = disk()
  const a = windowOn(d)
  globalThis.uni.setStorageSync = () => { throw new Error('QuotaExceededError') }
  a.writes.keepDraft(4, 'client', { value: 'not on disk', expected: 'A' })
  dialogs({ choose: false })
  assert.equal(await a.writes.confirmLeaveWithDrafts(4), false)
  dialogs({ choose: true, copyOk: false })
  assert.equal(await a.writes.confirmLeaveWithDrafts(4), false)
})

test('F3 存储恢复后，离开前补写进去，弹窗回到「已留在这台电脑上」', async () => {
  const d = disk()
  const a = windowOn(d)
  const broken = () => { throw new Error('QuotaExceededError') }
  globalThis.uni.setStorageSync = broken
  a.writes.keepDraft(4, 'client', { value: 'later on disk', expected: 'A' })
  d.bind()
  const { modals } = dialogs({ choose: true })
  assert.equal(await a.writes.confirmLeaveWithDrafts(4), true)
  assert.equal(modals[0].title, t('projects.unsaved.leaveTitle'))
  assert.match(JSON.stringify(d.data[STORE]), /later on disk/)
})

test('F3 20 种语言都有新加的几句', async () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const { readdirSync } = await import('node:fs')
  const locales = readdirSync(dir).filter((x) => /^[a-z]{2}-[A-Z]{2}$/.test(x))
  assert.equal(locales.length, 20)
  for (const locale of locales) {
    const u = (await import(new URL(`${locale}/projects.js`, dir).href)).default.unsaved
    for (const key of ['leaveTitleNotKept', 'leaveBodyNotKept', 'copyAndLeave', 'copyAndDiscard', 'copyLine', 'copyFailed']) assert.ok(u[key], `${locale} 缺 ${key}`)
    assert.match(u.leaveBodyNotKept, /\{fields\}/, locale)
    assert.match(u.copyLine, /\{field\}[\s\S]*\{value\}/, locale)
  }
})

// ---- F7：同一批没存上的字只问一次（欢迎页先落盘问一次，接着 leaveWorkbench 又检查一次） ----

test('F7 同一次离开连着检查两次、字没变：只问一次', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '没存上', expected: 'A' })
  const { modals } = dialogs({ choose: true })
  const attempt = a.writes.leaveAttempt() // 第三轮（N4）：同意只管同一次离开
  assert.equal(await a.writes.confirmLeaveWithDrafts(3, attempt), true)
  assert.equal(await a.writes.confirmLeaveWithDrafts(3, attempt), true)
  assert.equal(modals.length, 1, '同一批字问了两次')
})

test('F7 他又改了字：再检查时重新问', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '第一次', expected: 'A' })
  const { modals } = dialogs({ choose: true })
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  a.writes.keepDraft(3, 'client', { value: '又改了', expected: 'A' })
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(modals.length, 2)
})

test('F7 选了「留在这里」：下次离开照样问', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '没存上', expected: 'A' })
  dialogs({ choose: true })
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  const stay = dialogs({ choose: false })
  // 先前同意过的那一批，被一次「留下」作废：这里先换一批字让它问，选留下
  a.writes.keepDraft(3, 'client', { value: '再改', expected: 'A' })
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), false)
  a.writes.keepDraft(3, 'client', { value: '没存上', expected: 'A' })
  const again = dialogs({ choose: true })
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(stay.modals.length, 1)
  assert.equal(again.modals.length, 1, '选留下以后再离开没问')
})

// ---- F4：退出应用 ----

function quitGuard(app, writes, overrides = {}) {
  const q = app.load('utils/desktopQuitGuard.js')
  return q.createDesktopQuitGuard({
    prepare: async () => ({ ready: true, running: 0, suspended: 0 }),
    abort: async () => ({ paused: 0 }),
    flush: q.flushQuitWorkbenches,
    confirm: (o) => writes.confirmQuitWithDrafts(o),
    progress: () => {}, errorText: (k) => k, wait: async () => {},
    ...overrides,
  })
}

test('F4 退出：留在本机的冲突草稿点名哪一栏，选「仍然离开」就能退出，字留到下次', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '我写的', expected: 'A', conflict: true })
  const off = a.writes.onQuitCommit(() => true) // 编辑框正提示着「被改过」
  const { modals } = dialogs({ choose: true })
  assert.deepEqual(await quitGuard(a.app, a.writes).prepare(), { ok: true })
  off()
  assert.equal(modals.length, 1)
  assert.match(modals[0].content, new RegExp(label('client')))
  assert.equal(modals[0].confirmText, t('projects.unsaved.leaveAnyway'))
  assert.match(JSON.stringify(d.data[STORE]), /我写的/)
})

test('F4 退出：选「留在这里」不退出；没有草稿时不问', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '我写的', expected: 'A' })
  dialogs({ choose: false })
  const stay = await quitGuard(a.app, a.writes).prepare()
  assert.equal(stay.ok, false)
  assert.equal(stay.cancelled, true)
  a.writes.takeDraft(3, 'client')
  const { modals } = dialogs({ choose: false })
  assert.deepEqual(await quitGuard(a.app, a.writes).prepare(), { ok: true })
  assert.equal(modals.length, 0)
})

test('F4 退出：本机存储写不进时提供复制后退出', async () => {
  const d = disk()
  const a = windowOn(d)
  globalThis.uni.setStorageSync = () => { throw new Error('QuotaExceededError') }
  a.writes.keepDraft(3, 'nextStep', { value: '只在内存里', expected: null })
  const { modals, copied } = dialogs({ choose: true })
  assert.deepEqual(await quitGuard(a.app, a.writes).prepare(), { ok: true })
  assert.equal(modals[0].confirmText, t('projects.unsaved.copyAndLeave'))
  assert.match(copied[0], /只在内存里/)
})

test('F4 退出：文档没存上仍然拦下，不因案件信息改动放松', async (ctx) => {
  const d = disk()
  const a = windowOn(d)
  const q = a.app.load('utils/desktopQuitGuard.js')
  const documents = {}
  q.registerQuitSave(documents, async () => ({ failed: 1 }))
  ctx.after(() => q.unregisterQuitSave(documents))
  const { modals } = dialogs({ choose: true })
  const result = await quitGuard(a.app, a.writes).prepare()
  assert.equal(result.ok, false)
  assert.equal(result.error, 'saveFailed')
  assert.equal(modals.length, 0)
})

test('F4 App.vue 的退出确认先问案件信息，再问版本', () => {
  const app = src('App.vue')
  assert.match(app, /import \{[^}]*confirmQuitWithDrafts[^}]*\} from '@\/components\/project-home\/profileWrites\.js'/)
  assert.match(app, /confirm: async \(options\) => \(await confirmQuitWithDrafts\(options\)\) && confirmProjectExit\(options\)/)
})

// ---- F5：离开前保存与补存共用一个 3 秒上限 ----

test('F5 服务不应答：离开检查 3 秒内问他，不是 6 秒', async (ctx) => {
  ctx.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 0 })
  try {
    const d = disk()
    const a = windowOn(d, { saveProjectProfileField: () => new Promise(() => {}) })
    a.writes.saveField(3, 'client', 'B', 'A')
    a.writes.keepDraft(3, 'nextStep', { value: 'draft', expected: 'old' })
    let modals = 0
    globalThis.uni.showModal = (o) => { modals++; o.success({ confirm: true }) }
    const leave = a.writes.confirmLeaveWithDrafts(3)
    await settle(); ctx.mock.timers.tick(3000); await settle(); await settle()
    assert.equal(modals, 1, '3 秒后还没问')
    assert.equal(await leave, true)
  } finally { ctx.mock.timers.reset() }
})

// ---- F6：没有写权限而没存成的字 ----

test('F6 只剩无权留下的字：离开不再说「下次补存」', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '无权的', expected: 'A', refused: true })
  const { modals } = dialogs({ choose: false })
  assert.equal(await a.writes.confirmLeaveWithDrafts(3), true)
  assert.equal(modals.length, 0)
})

test('F6 retryDrafts 返回每一格的结果', async () => {
  const d = disk()
  const a = windowOn(d, { saveProjectProfileField: async () => { throw Object.assign(new Error('无权'), { code: 1, reason: 'FORBIDDEN' }) } })
  a.writes.keepDraft(3, 'client', { value: '甲', expected: 'A' })
  const results = await a.writes.retryDrafts(3)
  assert.ok(Array.isArray(results))
  assert.deepEqual(results.map((r) => [r.fieldKey, r.state]), [['client', 'forbidden']])
})

const run = (name, fn) => test(name, (ctx) => quiet(() => fn(ctx)))

run('F6 自动补存时后端说无权：残留区马上列出，并请宿主重新认身份', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED } })
  w.db.denied = true
  let memberReads = 0
  const members = w.api.getProjectMembers
  w.api.getProjectMembers = (...args) => { memberReads++; return members(...args) }
  const me = await person(ctx, w, { storage: { [STORE]: [['7|3|client', { seq: 1, draft: { value: '离线写的', expected: FILLED.client } }]] } })
  try {
    const before = memberReads
    await me.pass(1500)
    assert.deepEqual(me.home.vm().unsaved.map((x) => x.value), ['离线写的'], '残留区没刷新')
    assert.ok(memberReads > before || w.db.reads > 0, '没请宿主重新认身份')
    assert.ok(me.writes().peekDraft(3, 'client').refused)
  } finally { me.end() }
})

run('F6 残留区「复制后丢弃」：复制「栏名：内容」，再从本机删掉', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, {})
  try {
    await me.edit('client'); me.typeInto(me.input(), '我写的')
    w.db.denied = true; w.db.members = 'ok'
    await blur(); await me.pass(1500)
    me.host.vm.localProjectMembers = [{ userId: 7, role: 'READ_ONLY' }]; await me.pass(200)
    const copied = []
    globalThis.uni.setClipboardData = (o) => { copied.push(o.data); setImmediate(() => o.success && o.success({})) }
    const btn = me.home.$('.home-leftover-copy')
    assert.ok(btn, '没有「复制后丢弃」')
    assert.equal(btn.textContent.trim(), t('projects.unsaved.copyAndDiscard'))
    await me.click(btn); await me.pass(200)
    assert.deepEqual(copied, [t('projects.unsaved.copyLine', { field: label('client'), value: '我写的' })])
    assert.equal(me.home.$('.home-leftover-text'), null)
    assert.equal(me.writes().peekDraft(3, 'client'), undefined)
    assert.doesNotMatch(JSON.stringify(me.storage[STORE] || []), /我写的/)
  } finally { me.end() }
})

run('F6 正提示「被改过」时切到别的栏：草稿仍是冲突，不会被自动补存', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, {})
  try {
    await me.edit('client'); me.typeInto(me.input(), '我写的')
    w.db.fields.client = '同事的'
    await blur(); await me.pass(1500)
    assert.ok(me.home.$('.profile-conflict'), '没提示被改过')
    await me.click(me.field('counterparty')); await me.pass(1300)
    assert.equal(me.writes().peekDraft(3, 'client').conflict, true, '切走后冲突标记丢了')
    const sent = w.db.sent.length
    await me.writes().retryDrafts(3); await me.pass(500)
    assert.equal(w.db.sent.length, sent, '冲突的草稿被自动补存了')
    assert.equal(w.db.fields.client, '同事的')
  } finally { me.end() }
})

run('F6 登录过期留下的字，打开后又切走：仍按过期留着，不自动补存', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { storage: { [STORE]: [['7|3|client', { seq: 1, draft: { value: '过期前写的', expected: FILLED.client, expired: true } }]] } })
  try {
    await me.edit('client')
    assert.equal(me.input().value, '过期前写的')
    await me.click(me.field('counterparty')); await me.pass(1300)
    assert.equal(me.writes().peekDraft(3, 'client')?.expired, true, '切走后过期标记丢了')
    const sent = w.db.sent.length
    await me.writes().retryDrafts(3); await me.pass(500)
    assert.equal(w.db.sent.length, sent, '过期留下的字被自动补存了')
  } finally { me.end() }
})

// ---- F7：原生菜单「文件 → 关闭项目」与切换器「关闭项目」走同一个检查 ----

const bodyOf = (text, from) => { const i = text.indexOf(from); assert.ok(i >= 0, from); return text.slice(i, text.indexOf('\n    },', i) + 7) }

test('F7 工作台里的菜单「关闭项目」交给工作台，和切换器走同一个离开出口', () => {
  const bridge = src('utils/appMenuBridge.js')
  const i = bridge.indexOf("case 'closeProject':")
  const body = bridge.slice(i, bridge.indexOf('case ', i + 5))
  assert.match(body, /state\.page === 'workbench'/)
  assert.match(body, /uni\.\$emit\(COMMAND_EVENT, \{ verb: 'closeProject' \}\)/)
  const menu = src('pages/project-overview/menuCommands.js')
  assert.match(menu, /case 'closeProject': await this\.leaveWorkbench\('\/pages\/project-list\/project-list'\); break/)
  const page = src('pages/project-overview/project-overview.vue')
  const close = bodyOf(page, 'async closeProjectFromSwitcher()')
  assert.match(close, /await this\.leaveWorkbench\('\/pages\/project-list\/project-list'\)/)
  assert.doesNotMatch(close, /runWelcomeCommand|runCommandById|flushBeforeLeaving/, '先落盘问一次再走离开出口，会弹两次')
})

test('F7 欢迎页打开文件夹：先落盘问过，leaveWorkbench 再检查时不再问', async () => {
  const d = disk()
  const a = windowOn(d)
  a.writes.keepDraft(3, 'client', { value: '没存上', expected: 'A' })
  const { modals } = dialogs({ choose: true })
  const attempt = a.writes.leaveAttempt() // runWelcomeCommand 交给两段检查的同一个 attempt
  const leaveWorkbench = async () => (await a.writes.confirmLeaveWithDrafts(3, attempt))
  const flushBeforeLeaving = async () => (await a.writes.confirmLeaveWithDrafts(3, attempt))
  assert.equal(await flushBeforeLeaving(), true)
  assert.equal(await leaveWorkbench(), true)
  assert.equal(modals.length, 1, '欢迎页打开文件夹问了两次')
})
