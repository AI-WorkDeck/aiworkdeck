// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览的保存：会话过期、换项目、慢网、无权、马上离开时，写的字去了哪里、有没有说一声（dev-board#2641）。
// 两个真宿主 + 真组件 + 真 store，只假网络与时钟；会话过期照 services/api.js 的真实次序。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { loadApp, t } from './_overview-mount.mjs'
import { FILLED, LATER, TASKS, blur, person, quiet, world } from './_slip-matrix.mjs'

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
