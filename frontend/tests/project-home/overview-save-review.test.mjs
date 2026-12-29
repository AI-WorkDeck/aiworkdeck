// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览的保存：会话过期、换项目、慢网、无权、马上离开时，写的字去了哪里、有没有说一声（dev-board#2641）。
// 两个真宿主 + 真组件 + 真 store，只假网络与时钟；会话过期照 services/api.js 的真实次序。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadApp, t } from './_overview-mount.mjs'
import { FILLED, LATER, TASKS, blur, person, quiet, settle, world } from './_slip-matrix.mjs'

const EXPIRED = `${t('projects.saveFailed')}｜${t('errors.sessionExpired')}`
const both = ['workbench', 'homePage']
const run = (name, fn) => test(name, (ctx) => quiet(() => fn(ctx)))
async function writing(ctx, host = 'workbench', key = 'client', text = '我写的') {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { host })
  await me.edit(key); if (text) me.typeInto(me.input(), text)
  return { w, me }
}

run('会话过期：说清没保存；同一个人重新登录后，打开那一格还给他，看一眼不会存，按回车才存', async (ctx) => {
  for (const host of both) for (const key of ['client', 'nextStep']) {
    const { w, me } = await writing(ctx, host, key)
    w.setNet('4010'); await blur(); await me.pass(1000)
    assert.deepEqual(me.app.toasts, [EXPIRED], host + key)
    assert.ok(me.signedOut)
    await me.login(); await me.edit(key)
    assert.equal(me.input().value, '我写的')
    const before = w.db.writes.length
    await blur(); await me.pass(1000)
    assert.equal(w.db.writes.length, before, '没动过就离开不算保存')
    window.HTMLElement.prototype.focus.call(me.input()); await me.press('Enter'); await me.pass(1000)
    assert.equal(w.db.fields[key], '我写的')
    me.end()
  }
})

run('会话过期是别的请求碰上的，而他正写到一半：同样留着、说一声；没写什么就不出声', async (ctx) => {
  for (const text of ['写到一半', '']) {
    const { w, me } = await writing(ctx, 'workbench', 'client', text)
    w.expire(); await me.pass(500)
    assert.deepEqual(me.app.toasts, text ? [EXPIRED] : [])
    await me.login(); await me.edit('client')
    assert.equal(me.input().value, text || FILLED.client)
    me.end()
  }
})

run('过期之前就没存成、已经留着的字，过期也不清', async (ctx) => {
  const { w, me } = await writing(ctx, 'workbench', 'client')
  w.setNet('fail'); await blur(); await me.pass(500); me.host.closeLeft(); await me.pass(200)
  assert.equal(me.writes().peekDraft(3, 'client').value, '我写的')
  w.expire(); await me.pass(200); await me.login(); await me.edit('client')
  assert.equal(me.input().value, '我写的')
  me.end()
})

run('过期之后换了另一个人登录：他看不到上一个人写的字；上一个人再回来也没有了。自己退出的同样清掉', async (ctx) => {
  for (const how of ['换人', '退出']) {
    const { w, me } = await writing(ctx, 'workbench', 'nextStep', '内部安排')
    w.setNet(how === '换人' ? '4010' : 'fail'); await blur(); await me.pass(1000)
    if (how === '换人') await me.login({ id: 8, role: 'USER' })
    else { globalThis.uni.removeStorageSync('checkba_user'); me.app.changeSession(); await me.login() }
    if (me.home.$('.profile-edit-btn')) { await me.edit('nextStep'); assert.equal(me.input().value, '旧的') }
    assert.doesNotMatch(document.body.innerHTML, /内部安排/)
    assert.equal(me.writes().peekDraft(3, 'nextStep'), undefined)
    await me.login()
    assert.equal(me.writes().peekDraft(3, 'nextStep'), undefined, how)
    me.end()
  }
})

test('会话的真实现：过期与自己退出分得开，过期时带上原来的用户编号；请求层两处清会话都说明是过期', () => {
  const stored = { checkba_session_id: 's', checkba_user: { id: 7 } }, got = []
  const source = readFileSync(new URL('../../src/utils/auth.js', import.meta.url), 'utf8').replace(/^import.*$/gm, '').replace(/^export /gm, '')
  const uni = { setStorageSync: (k, v) => { stored[k] = v }, removeStorageSync: (k) => { delete stored[k] }, getStorageSync: (k) => stored[k] ?? '' }
  const auth = new Function('uni', 'getAppLanguage', 'window', source + '\nreturn { clearSession, onSessionChanged }')(uni, () => 'zh-CN', undefined)
  auth.onSessionChanged((e) => got.push(e))
  auth.clearSession({ expired: true })
  Object.assign(stored, { checkba_session_id: 's', checkba_user: { id: 7 } }); auth.clearSession()
  assert.deepEqual(got, [{ otherTab: false, expired: true, userId: 7 }, { otherTab: false, expired: false, userId: 7 }])
  const api = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
  assert.equal(api.match(/clearSession\(\{ expired: true \}\)/g).length, 2)
  assert.doesNotMatch(api, /clearSession\(\)/)
})

run('面板的项目编号原地由 3 换成 4、4 的资料还没到：写的字存到 3，一个字都不发给 4', async (ctx) => {
  const { w, me } = await writing(ctx, 'workbench', 'client')
  const sent = [], save = w.api.saveProjectProfileField
  w.api.saveProjectProfileField = (pid, ...rest) => { sent.push([pid, ...rest]); return pid === 3 ? save(pid, ...rest) : Promise.resolve({ data: {} }) }
  Object.assign(me.host.vm, { projectId: 4, project: { id: 4, userId: 7 } }); await me.pass(1500)
  assert.deepEqual(sent, [[3, 'client', '我写的', FILLED.client]])
  me.end()
})
run('同上，正提示着「被改过」：留到 3 的名下，4 里没有。4 的资料到没到都一样', async (ctx) => {
  for (const cached of [false, true]) {
    const { w, me } = await writing(ctx, 'workbench', 'client')
    if (cached) { me.app.load('utils/projectOverviewStore.js').loadOverviewPart(4, 'profile'); await me.pass(200) }
    w.db.fields.client = '同事的'; await blur(); await me.pass(1500)
    Object.assign(me.host.vm, { projectId: 4, project: { id: 4, userId: 7 } }); await me.pass(1500)
    assert.equal(me.writes().peekDraft(3, 'client')?.value, '我写的', String(cached))
    assert.equal(me.writes().peekDraft(4, 'client'), undefined)
    me.end()
  }
})

run('慢网：第一次还在路上就又打开同一格，等它落库之后才存第二次——原值换成刚存进去的，不把自己写的当成别人改的', async (ctx) => {
  for (const host of both) for (const key of ['client', 'nextStep']) {
    const { w, me } = await writing(ctx, host, key, '第一次')
    w.setNet('300'); await blur(); await me.pass(50)
    await me.click(me.field(key))
    me.typeInto(me.input(), '第二次'); await me.pass(1500) // 第一次在这期间落库
    await blur(); await me.pass(1500)
    assert.deepEqual(w.db.sent.map((x) => x.slice(1)), [['第一次', key === 'client' ? FILLED.client : '旧的'], ['第二次', '第一次']], host + key)
    assert.equal(w.db.fields[key], '第二次')
    assert.equal(me.home.$('.profile-conflict'), null)
    me.end()
  }
})
run('同上，又打开之后还没动：框里换成刚存进去的，离开不再存；这期间同事改了的，照样拦下', async (ctx) => {
  const { w, me } = await writing(ctx, 'workbench', 'client', '第一次')
  w.setNet('300'); await blur(); await me.pass(50); await me.click(me.field('client')); await me.pass(1500)
  assert.equal(me.input().value, '第一次')
  me.typeInto(me.input(), '第二次'); w.db.fields.client = '同事的'; await blur(); await me.pass(1500)
  assert.equal(w.db.fields.client, '同事的')
  assert.equal(me.home.$('.profile-conflict-text').textContent, '同事的')
  me.end()
})

test('存的途中又写了、又留下的字：前一次存成时不跟着清掉，原值也跟上；更早留下的、一样的才清', async () => {
  let ok
  const { load } = loadApp({ api: { saveProjectProfileField: (pid, key, value) => new Promise((r) => { ok = () => r({ data: { fieldKey: key, fieldValue: value, source: 'user' } }) }) } })
  const { saveField, keepDraft, peekDraft } = load('components/project-home/profileWrites.js')
  keepDraft(3, 'client', { value: '很早的', expected: '旧' })
  let run = saveField(3, 'client', '第一次', '旧')
  keepDraft(3, 'client', { value: '后来写的', expected: '旧' })
  ok(); await run
  assert.deepEqual([peekDraft(3, 'client').value, peekDraft(3, 'client').expected], ['后来写的', '第一次'])
  run = saveField(3, 'client', '后来写的', '第一次'); ok(); await run
  assert.equal(peekDraft(3, 'client'), undefined)
})

run('没有写权限：说一声，写的字原样摆着能选中复制；又能写了，打开那一格还给他', async (ctx) => {
  const { w, me } = await writing(ctx, 'workbench', 'client')
  w.db.denied = true; w.db.members = 'ok'
  await blur(); await me.pass(1500)
  assert.equal(me.app.toasts.length, 1)
  me.host.vm.localProjectMembers = [{ userId: 7, role: 'READ_ONLY' }]; await me.pass(200)
  assert.equal(me.home.$('.profile-edit-btn'), null)
  assert.equal(me.home.$('.home-leftover-text').textContent, '我写的')
  assert.match(me.home.$('.home-leftover-title').textContent, /客户.*保存失败/)
  // 左栏切走再回来，还在
  me.host.closeLeft(); await me.pass(200); me.host.openLeft(); await me.pass(500)
  me.host.vm.localProjectMembers = [{ userId: 7, role: 'READ_ONLY' }]; await me.pass(200)
  assert.equal(me.home.$('.home-leftover-text').textContent, '我写的')
  w.db.denied = false; me.host.vm.localProjectMembers = [{ userId: 7, role: 'PARTICIPANT' }]; await me.pass(500)
  assert.equal(me.home.$('.home-leftover-text'), null)
  await me.edit('client'); assert.equal(me.input().value, '我写的')
  me.end()
  const css = readFileSync(new URL('../../src/components/project-home/project-home-pane.scss', import.meta.url), 'utf8')
  assert.match(css, /\.home-leftover-text \{[^}]*user-select: text/)
})

run('提示着「被改过」时点「收起」：说一声没存成；再打开两边都在', async (ctx) => {
  const { w, me } = await writing(ctx, 'workbench', 'client')
  w.db.fields.client = '同事的'; await me.press('Enter'); await me.pass(1500)
  assert.deepEqual(me.app.toasts, [])
  await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
  assert.deepEqual(me.app.toasts, ['保存失败'])
  await me.edit('client')
  assert.deepEqual([me.input().value, me.home.$('.profile-conflict-text').textContent], ['我写的', '同事的'])
  me.end()
})

run('点「标为完成」「撤销」后马上离开，后端因为刚被别人改过而没做：照样说一声', async (ctx) => {
  for (const host of both) for (const act of ['完成', '撤销']) {
    const w = world({ tasks: LATER(), fields: { ...FILLED, nextStep: '手填' } })
    const me = await person(ctx, w, { host })
    if (act === '撤销') { await me.click(me.next.$('.next-complete')); await me.pass(1500) }
    w.setNet('changed')
    await me.click(me.next.$(act === '完成' ? '.next-complete' : '.next-undo-btn')); me.leavePage(); await me.pass(1500)
    assert.deepEqual(me.app.toasts, [t(act === '完成' ? 'projects.next.completeBlocked' : 'projects.next.undoBlocked')], host + act)
    me.end()
  }
})

test('客户名、下一步原文不进控制台：四个案件信息请求都不打印内容；没存成时打印的错误里也没有', async () => {
  const api = readFileSync(new URL('../../src/services/api.js', import.meta.url), 'utf8')
  for (const name of ['getProjectProfile', 'saveProjectProfileField', 'completeProjectNextStep', 'restoreProjectNextStep']) {
    const at = api.indexOf(`export function ${name}(`)
    assert.match(api.slice(at, api.indexOf('\n}', at)), /logBody: false/, name)
  }
  const { saveErrorText } = loadApp({ real: ['utils/errorToast.js'] }).load('components/project-home/profileWrites.js')
  const printed = [], { warn } = console
  console.warn = (...a) => printed.push(JSON.stringify(a.map((x) => (x instanceof Error ? { ...x, message: x.message } : x))))
  try { saveErrorText(Object.assign(new Error('改过了'), { code: 1, reason: 'PROFILE_CHANGED', data: { field: { fieldValue: '某某公司' } } })) } finally { console.warn = warn }
  assert.equal(printed.length, 1)
  assert.doesNotMatch(printed[0], /某某公司/)
})

// ---- 复核第二轮跑出来的窄路径 ----
const defer = () => { const d = {}; d.promise = new Promise((ok, no) => Object.assign(d, { ok, no })); return d }
/** 只要写入模块：save 的每次调用各留一个把手，由测试决定何时、怎样回来 */
function module(user = { id: 7 }) {
  const saves = [], reads = []
  const store = { checkba_user: user }
  const app = loadApp({ api: {
    saveProjectProfileField: (pid, key, value, expected) => { const d = defer(); saves.push({ ...d, value, expected, land: () => d.ok({ data: { fieldKey: key, fieldValue: value, source: 'user' } }) }); return d.promise },
    getProjectProfile: () => { const d = defer(); reads.push(d); return d.promise },
  } })
  Object.assign(globalThis.uni, { getStorageSync: (k) => store[k] ?? '', removeStorageSync: (k) => { delete store[k] } })
  return { app, saves, reads, login: (id) => { store.checkba_user = { id }; app.changeSession() }, ...app.load('components/project-home/profileWrites.js'), store: app.load('utils/projectOverviewStore.js') }
}

test('冲突的回包没带现值、正在重读时换了另一个人登录：上一个人的字谁的名下都不留，读到的也不写进缓存', async () => {
  const m = module()
  const run = m.saveField(3, 'nextStep', '甲的内部安排', '旧')
  m.saves[0].no(Object.assign(new Error('x'), { code: 1, reason: 'PROFILE_CHANGED' })); await settle()
  assert.equal(m.reads.length, 1)
  m.login(8); m.store.putOverviewPart(3, 'profile', [{ fieldKey: 'nextStep', fieldValue: '乙看到的', source: 'user' }])
  m.reads[0].ok({ data: { fields: [{ fieldKey: 'nextStep', fieldValue: '甲读到的', source: 'user' }] } })
  const result = await run
  assert.equal(result.state, 'gone')
  assert.equal(m.store.profileField(3, 'nextStep'), '乙看到的')
  // 就算有人照着这个结果去留字，也进不了乙的名下，甲回来也没有
  m.keepDraft(3, 'nextStep', { value: '甲的内部安排' }, { who: result.who, seq: result.seq })
  assert.equal(m.peekDraft(3, 'nextStep'), undefined)
  m.login(7); assert.equal(m.peekDraft(3, 'nextStep'), undefined)
})

test('卡住的旧保存在过期、重新登录、存成新字之后才失败：旧字不再冒出来，也不再说没存成', async () => {
  const m = module()
  const first = m.saveField(3, 'client', '旧字', null); await settle()
  m.app.expireSession(); m.login(7)
  const second = m.saveField(3, 'client', '新字', null); await settle()
  m.saves[1].land(); assert.equal((await second).state, 'saved')
  m.saves[0].no(new Error('network'))
  assert.equal((await first).state, 'superseded')
  assert.equal(m.peekDraft(3, 'client'), undefined)
})

test('先存 A、再存 B 排着队，又把 A 写回来留着：第一次存成不清它，B 存成之后仍还给他', async () => {
  const m = module()
  const a = m.saveField(3, 'client', 'A', null), b = m.saveField(3, 'client', 'B', null)
  m.keepDraft(3, 'client', { value: 'A', expected: null })
  await settle(); m.saves[0].land(); await a; await settle()
  assert.equal(m.peekDraft(3, 'client').value, 'A')
  m.saves[1].land(); await b
  assert.deepEqual([m.peekDraft(3, 'client').value, m.peekDraft(3, 'client').expected], ['A', 'B'])
})

const nativeType = (box, ...values) => { for (const v of values) { box.value = v; box.dispatchEvent(new window.Event('input', { bubbles: true })) } }
run('慢网下又打开同一格，只加了空格、或打一个字又删掉：落库后框里换成刚存的，离开不会把旧的写回去；真改过的不动', async (ctx) => {
  for (const host of both) for (const key of ['client', 'nextStep']) for (const [name, keys] of [['加空格', [' ']], ['打一个字又删掉', ['x', '']], ['真改了', ['改']]]) {
    const { w, me } = await writing(ctx, host, key, 'Y')
    const old = key === 'client' ? FILLED.client : '旧的'
    w.setNet('300'); await blur(); await me.pass(50); await me.click(me.field(key))
    assert.equal(me.input().value, old)
    nativeType(me.input(), ...keys.map((k) => old + k)); await me.pass(1500)
    assert.equal(me.input().value, name === '真改了' ? old + '改' : 'Y', host + key + name)
    await blur(); await me.pass(1500)
    assert.equal(w.db.fields[key], name === '真改了' ? old + '改' : 'Y', host + key + name)
    assert.equal(w.db.sent.length, name === '真改了' ? 2 : 1)
    assert.equal(me.home.$('.profile-conflict'), null)
    me.end()
  }
})

run('正用拼音打字时上一次保存恰好存成：组合途中不碰输入框，上屏之后再按同一条规则来', async (ctx) => {
  for (const key of ['client', 'nextStep']) for (const picked of ['张三', '']) {
    const { w, me } = await writing(ctx, 'workbench', key, 'Y')
    const old = key === 'client' ? FILLED.client : '旧的'
    w.setNet('300'); await blur(); await me.pass(50); await me.click(me.field(key))
    const box = me.input(), fire = (type) => box.dispatchEvent(new window.Event(type, { bubbles: true }))
    // 单行框是 uni 的：它在自己的输入框上就把组合事件拦下，并在上屏约 100 毫秒后补发一次节流过的旧值
    if (key === 'client') for (const type of ['compositionstart', 'compositionend']) box.addEventListener(type, (e) => e.stopPropagation())
    fire('compositionstart'); nativeType(box, old + 'zhang'); await me.pass(1500) // 这期间落库
    assert.equal(w.db.fields[key], 'Y')
    assert.equal(box.value, old + 'zhang', '组合途中原样')
    nativeType(box, old + picked); fire('compositionend'); await me.pass(100)
    if (key === 'client') box.dispatchEvent(new window.CustomEvent('input', { bubbles: true, detail: { value: old + picked } }))
    await me.pass(300)
    assert.equal(me.input().value, picked ? old + picked : 'Y')
    await blur(); await me.pass(1500)
    assert.equal(w.db.fields[key], picked ? old + picked : 'Y')
    assert.equal(me.home.$('.profile-conflict'), null)
    me.end()
  }
})

run('刚上屏就点别处、刚回填就点别处（框里还没换过来）：都不会把旧的写回去', async (ctx) => {
  for (const [wait, added] of [[0, ''], [170, ''], [0, '三']]) { // 最后一组真的改了：照存，也不当成别人改的
    const { w, me } = await writing(ctx, 'workbench', 'client', 'Y')
    w.setNet('300'); await blur(); await me.pass(50); await me.click(me.field('client'))
    const box = me.input(), fire = (type) => box.dispatchEvent(new window.Event(type, { bubbles: true }))
    fire('compositionstart'); nativeType(box, FILLED.client + 'z'); await me.pass(1500)
    nativeType(box, FILLED.client + added); fire('compositionend'); await me.pass(wait, 10)
    box.value = FILLED.client + added // uni 晚一拍才把新的写进框
    box.dispatchEvent(new window.CustomEvent('blur', { detail: { value: FILLED.client + added } })); await me.pass(1500)
    assert.equal(w.db.fields.client, added ? FILLED.client + added : 'Y', wait + added)
    assert.equal(w.db.sent.length, added ? 2 : 1)
    assert.equal(me.home.$('.profile-conflict'), null)
    me.end()
  }
})

test('两个页签：一个页签发现登录过期，另一个收到的也是「过期」并知道原来是谁；自己退出、重新登录之后不带这个标记', () => {
  const stored = {}, source = readFileSync(new URL('../../src/utils/auth.js', import.meta.url), 'utf8').replace(/^import.*$/gm, '').replace(/^export /gm, '')
  const tabs = []
  const tab = () => {
    let onStorage
    const got = [], me = { got }
    const change = (k, v) => { const old = stored[k]; if (v === undefined) delete stored[k]; else stored[k] = JSON.stringify(typeof v === 'object' ? { type: 'object', data: v } : v); queue.push([me, { key: k, oldValue: old ?? null, newValue: stored[k] ?? null }]) }
    const uni = { setStorageSync: change, removeStorageSync: (k) => k in stored && change(k), getStorageSync: (k) => { if (!(k in stored)) return ''; const v = JSON.parse(stored[k]); return v && v.type === 'object' ? v.data : v } }
    Object.assign(me, new Function('uni', 'getAppLanguage', 'window', source + '\nreturn { saveSession, clearSession, onSessionChanged }')(uni, () => 'zh-CN', { addEventListener: (_, fn) => { onStorage = fn } }))
    me.onSessionChanged((e) => got.push(e)); me.receive = (e) => onStorage(e); tabs.push(me)
    return me
  }
  const queue = [], a = tab(), b = tab()
  // storage 事件是异步的：发生时另一个页签已经写完一整串
  const deliver = () => { for (const [from, e] of queue.splice(0)) for (const t of tabs) if (t !== from) t.receive(e); return b.got.splice(0) }
  a.saveSession('s1', { id: 7 }); deliver()
  a.clearSession({ expired: true })
  const seen = deliver()
  assert.ok(seen.length > 0 && seen.every((e) => e.otherTab && e.expired && e.userId === 7), JSON.stringify(seen))
  a.saveSession('s2', { id: 7 })
  assert.ok(deliver().every((e) => e.otherTab && !e.expired))
  a.clearSession()
  const out = deliver()
  assert.ok(out.length > 0 && out.every((e) => !e.expired), '自己退出')
  assert.deepEqual(Object.keys(stored), [])
})

run('过期是另一个页签发现的：本页签写到一半的字留下、说一声，同一个人登录回来还给他；那边是自己退出就清掉', async (ctx) => {
  for (const expired of [true, false]) {
    const { me } = await writing(ctx, 'workbench', 'client', '写到一半')
    globalThis.uni.removeStorageSync('checkba_user')
    me.app.changeSession(expired ? { otherTab: true, expired: true, userId: 7 } : { otherTab: true }); await me.pass(300)
    assert.deepEqual(me.app.toasts.filter((x) => x.startsWith('保存失败')), expired ? [EXPIRED] : [])
    await me.login(); await me.edit('client')
    assert.equal(me.input().value, expired ? '写到一半' : FILLED.client)
    me.end()
  }
})

run('打字途中被改成只读：与保存被拒时一样，说一声、字摆在左栏能复制；恢复之后打开那一格还给他。成了客户的不摆', async (ctx) => {
  for (const role of ['READ_ONLY', 'CLIENT']) {
    const { me } = await writing(ctx, 'workbench', 'client', '写到一半')
    me.host.vm.localProjectMembers = [{ userId: 7, role }]; await me.pass(300)
    assert.equal(me.input(), null)
    assert.deepEqual(me.app.toasts, ['保存失败'])
    assert.equal(me.home.$('.home-leftover-text')?.textContent, role === 'CLIENT' ? undefined : '写到一半')
    me.host.vm.localProjectMembers = [{ userId: 7, role: 'PARTICIPANT' }]; await me.pass(300)
    assert.equal(me.home.$('.home-leftover-text'), null)
    await me.edit('client'); assert.equal(me.input().value, '写到一半')
    me.end()
  }
})

// ---- 退出应用（Cmd+Q、关窗口、Windows 点右上角）：主进程等渲染进程回话之后才停后端 ----
/** 照 App.vue 的接法用真的退出守卫；返回它给主进程的回话。stopBackend 之后的请求一律连不上 */
async function quit(me, { stopBackend = false } = {}) {
  const { createDesktopQuitGuard, flushQuitWorkbenches } = me.app.load('utils/desktopQuitGuard.js')
  if (stopBackend) for (const name of ['saveProjectProfileField', 'completeProjectNextStep']) me.api[name] = async () => { throw { errMsg: 'request:fail' } }
  let reply = null, waited = 0
  createDesktopQuitGuard({ prepare: async () => ({ ready: true }), abort: async () => ({ paused: 0 }), flush: flushQuitWorkbenches, progress: () => {}, errorText: (k) => k }).prepare().then((r) => { reply = r })
  while (!reply && waited < 20000) { await me.pass(50); waited += 50 }
  return { ...reply, waited }
}
async function quitting(ctx, host, key, net = '0') {
  const { w, me } = await writing(ctx, host, key)
  w.setNet(net); me.api = w.api
  return { w, me }
}

run('写到一半退出应用：先存下再回话，后端在这之后才停', async (ctx) => {
  for (const host of both) for (const key of ['client', 'nextStep']) for (const net of ['0', '300']) {
    const { w, me } = await quitting(ctx, host, key, net)
    const reply = await quit(me)
    assert.equal(reply.ok, true, host + key + net)
    assert.equal(w.db.fields[key], '我写的', '回话时已经落库')
    assert.deepEqual(w.db.sent.length, 1)
    me.end()
  }
})

run('刚按完回车、刚切走左栏就退出：等在途的那次；什么都没写就不耽误', async (ctx) => {
  const { w, me } = await quitting(ctx, 'workbench', 'client', '300')
  await me.press('Enter'); me.host.closeLeft(); await me.pass(20)
  assert.equal((await quit(me)).ok, true)
  assert.equal(w.db.fields.client, '我写的')
  me.end()
  const idle = await writing(ctx, 'workbench', 'client', '')
  const reply = await quit(idle.me)
  assert.ok(reply.ok && reply.waited <= 100, String(reply.waited))
  assert.equal(idle.w.db.writes.length, 0)
  idle.me.end()
})

// dev-board#2954：存不上不再由退出守卫的保存段拦下（那样只有一句「没存上」、没得选），改由退出确认点名问他
run('退出时才发现已被别人改过，或正提示着：不盖掉、不悄悄丢，字还在；退出确认点名这一栏，留下就不退，不保存才退', async (ctx) => {
  for (const shown of [false, true]) {
    const { w, me } = await quitting(ctx, 'workbench', 'client')
    w.db.fields.client = '同事的'
    if (shown) { await me.press('Enter'); await me.pass(1500) }
    const reply = await quit(me)
    assert.deepEqual([reply.ok, w.db.fields.client, me.input().value], [true, '同事的', '我写的'], String(shown))
    assert.equal(me.home.$('.profile-conflict-text').textContent, '同事的')
    assert.equal(me.writes().peekDraft(3, 'client').value, '我写的', String(shown))
    const { confirmQuitWithDrafts } = me.writes()
    for (const confirm of [false, true]) {
      let asked = null
      globalThis.uni.showModal = (o) => { asked = o; o.success({ confirm }) }
      let out
      confirmQuitWithDrafts().then((v) => { out = v })
      for (let i = 0; i < 120 && out === undefined; i++) await me.pass(50)
      assert.equal(out, confirm, String(shown) + confirm)
      assert.match(asked.content, new RegExp(t('projects.profileField.client')))
    }
    assert.equal(w.db.fields.client, '同事的', '退出确认不盖掉别人的')
    me.end()
  }
})

run('刚才没存成、还给他的字，后端已经恢复：退出时再存一次', async (ctx) => {
  const { w, me } = await quitting(ctx, 'workbench', 'client', 'fail')
  await blur(); await me.pass(1000)
  assert.notEqual(w.db.fields.client, '我写的')
  assert.equal((await quit(me)).ok, true)
  assert.equal(w.db.fields.client, '我写的')
  me.end()
})

run('后端停着、或一直不回话：不拦退出，最多等 1.5 秒左右', async (ctx) => {
  for (const how of ['停着', '不回话']) {
    const { me } = await quitting(ctx, 'workbench', 'client')
    if (how === '不回话') me.api.saveProjectProfileField = () => new Promise(() => {})
    const reply = await quit(me, { stopBackend: how === '停着' })
    assert.equal(reply.ok, true, how)
    assert.ok(reply.waited <= 1700, how + reply.waited)
    me.end()
  }
})

test('主进程先等渲染进程回话，再停后端；三个入口都走同一次握手', () => {
  const main = readFileSync(new URL('../../../desktop/main/main.js', import.meta.url), 'utf8')
  const quitting = main.slice(main.indexOf("app.on('before-quit'"), main.indexOf('async function finishServicesShutdownAndExit'))
  assert.ok(quitting.indexOf('await prepareRendererForQuit()') > 0 && quitting.indexOf('await prepareRendererForQuit()') < quitting.indexOf('await finishServicesShutdownAndExit()'))
  const close = main.slice(main.indexOf("createdWindow.on('close'"), main.indexOf("createdWindow.on('closed'"))
  assert.match(close, /process\.platform !== 'darwin'\) \{ app\.quit\(\); return \}/)
  assert.match(close, /prepareRendererForQuit\(\)/)
  const app = readFileSync(new URL('../../src/App.vue', import.meta.url), 'utf8')
  assert.match(app, /flush: flushQuitWorkbenches/)
})
