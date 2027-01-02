// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览案件信息没存上时（dev-board#2954 简化版）：
// 1 字留在原处，旁边写「未保存」，给「再存一次」，不自动重试；
// 2 没存上的字只在这个窗口的内存里，切到项目里的文档再回来、或别处刷新了内容，都还在；
// 3 关项目、切项目、回欢迎页、关窗口 / 退出之前，把每一栏再存一次（最多等 5 秒）；还存不上就点名问「留在这里 / 不保存，离开」，只管这一次；
// 4 每次保存都带原值比对，被别处改过就不盖掉，字留着并说「别处已改过」；
// 5 不写本机存储、不碰剪贴板、不在后台重试。
// 两个真宿主 + 真组件 + 真 store，只假网络与时钟。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { chatOpeningMethods } from '../../src/pages/project-overview/chatOpening.js'
import { t } from './_overview-mount.mjs'
import { COLLEAGUE, FILLED, TASKS, person, quiet, world } from './_slip-matrix.mjs'

const run = (name, fn) => test(name, (ctx) => quiet(() => fn(ctx)))
const src = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')

/** 后端不通：每一次保存都失败（记下发出的请求），直到 up() */
function down(w) {
  const real = w.api.saveProjectProfileField
  w.api.saveProjectProfileField = async (pid, k, v, expected) => { w.db.sent.push([k, v, expected]); await new Promise((r) => setTimeout(r, 100)); throw new Error('network') }
  return () => { w.api.saveProjectProfileField = real }
}
async function failed(ctx, { key = 'client', text = '我写的', host = 'workbench' } = {}) {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { host })
  const up = down(w)
  await me.edit(key); me.typeInto(me.input(), text)
  await me.press('Enter'); await me.pass(1000)
  return { w, me, up }
}
const notice = (me, key) => me.home.$(`.profile-unsaved[data-unsaved="${key}"]`)
const noticeText = (me, key) => {
  const el = notice(me, key)
  return el && { text: el.querySelector('.profile-unsaved-text')?.textContent, mark: el.querySelector('.profile-unsaved-mark')?.textContent, retry: el.querySelector('.profile-unsaved-retry')?.textContent }
}
function modal(answer) {
  const asked = []
  globalThis.uni.showModal = (o) => { asked.push(o); o.success({ confirm: answer, cancel: !answer }) }
  return asked
}
/** 走着假时钟等一个承诺 */
async function settleWith(me, promise, ms = 8000) {
  let out, done = false, waited = 0
  promise.then((v) => { out = v; done = true })
  while (!done && waited < ms) { await me.pass(50); waited += 50 }
  return { done, out, waited }
}

// ---- 1 ----
run('1 没存成：字留在框里，旁边写「未保存」，有「再存一次」；不自动重试；点了才存', async (ctx) => {
  const { w, me, up } = await failed(ctx)
  assert.equal(me.input().value, '我写的')
  assert.deepEqual(noticeText(me, 'client') && [noticeText(me, 'client').mark, noticeText(me, 'client').retry], [t('projects.unsaved.mark'), t('projects.unsaved.saveAgain')])
  assert.equal(w.db.sent.length, 1)
  await me.pass(60000)
  assert.equal(w.db.sent.length, 1, '不在后台自动重试')
  up()
  await me.click(notice(me, 'client').querySelector('.profile-unsaved-retry')); await me.pass(1000)
  assert.equal(w.db.fields.client, '我写的')
  assert.deepEqual(w.db.sent.at(-1), ['client', '我写的', FILLED.client], '再存一次也带原值')
  assert.equal(notice(me, 'client'), null)
  me.end()
})

run('1 收起编辑后：平时的视图里也写着没存上的字、「未保存」和「再存一次」', async (ctx) => {
  for (const key of ['client', 'nextStep']) {
    const { w, me, up } = await failed(ctx, { key })
    await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
    assert.equal(me.header().editing, false)
    assert.deepEqual(noticeText(me, key), { text: '我写的', mark: t('projects.unsaved.mark'), retry: t('projects.unsaved.saveAgain') }, key)
    up()
    await me.click(notice(me, key).querySelector('.profile-unsaved-retry')); await me.pass(1000)
    assert.equal(w.db.fields[key], '我写的', key)
    assert.equal(notice(me, key), null, key)
    me.end()
  }
})

// ---- 2 ----
run('2 切到项目里的文档再回来：字和「未保存」都还在，打开那一格还是他写的', async (ctx) => {
  const { me } = await failed(ctx)
  me.host.closeLeft(); await me.pass(300)
  assert.ok(!me.home.vm())
  me.host.openLeft(); await me.pass(1500)
  assert.deepEqual(noticeText(me, 'client'), { text: '我写的', mark: t('projects.unsaved.mark'), retry: t('projects.unsaved.saveAgain') })
  await me.edit('client')
  assert.equal(me.input().value, '我写的')
  me.end()
})

run('2 别处刷新了内容：不替换他的字；内容变了就说「别处已改过」', async (ctx) => {
  const { w, me } = await failed(ctx)
  await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
  me.host.foreground(); await me.pass(1500)
  assert.equal(noticeText(me, 'client').text, '我写的')
  assert.equal(noticeText(me, 'client').mark, t('projects.unsaved.mark'))
  w.db.fields.client = '刷新来的'
  me.host.foreground(); await me.pass(1500)
  assert.equal(noticeText(me, 'client').text, '我写的')
  assert.equal(noticeText(me, 'client').mark, t('projects.unsaved.conflictMark'))
  await me.edit('client')
  assert.equal(me.input().value, '我写的')
  me.end()
})

// ---- 3 ----
run('3 离开前：光标还在的那一格、正在存的那一格、下一步，都再存一次；存上了就直接走，不问', async (ctx) => {
  for (const how of ['cursor', 'midSave', 'nextStep', 'failedThenUp']) {
    const key = how === 'nextStep' ? 'nextStep' : 'client'
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w)
    const asked = modal(false)
    if (how === 'failedThenUp') {
      const up = down(w)
      await me.edit(key); me.typeInto(me.input(), '新写的'); await me.press('Enter'); await me.pass(1000)
      up()
    } else {
      if (how === 'midSave') w.setNet('2000')
      await me.edit(key); me.typeInto(me.input(), '新写的')
      if (how === 'midSave') { await me.press('Enter'); await me.pass(100) }
    }
    const { done, out } = await settleWith(me, me.writes().confirmLeaveWithDrafts(3))
    assert.deepEqual([done, out, w.db.fields[key], asked.length], [true, true, '新写的', 0], how)
    me.end()
  }
})

run('3 还存不上：点名那一栏问他；「留在这里」原样不动，「不保存，离开」放行且只管这一次', async (ctx) => {
  const { w, me } = await failed(ctx)
  const label = t('projects.profileField.client')
  let asked = modal(false)
  const stay = await settleWith(me, me.writes().confirmLeaveWithDrafts(3))
  assert.deepEqual([stay.done, stay.out], [true, false])
  assert.equal(asked.length, 1)
  assert.ok(asked[0].content.includes(label), asked[0].content)
  assert.deepEqual([asked[0].title, asked[0].cancelText, asked[0].confirmText], [t('projects.unsaved.leaveTitle'), t('projects.unsaved.stay'), t('projects.unsaved.discardLeave')])
  assert.equal(w.db.sent.length, 2, '离开前又存了一次')
  assert.equal(noticeText(me, 'client').text ?? me.input().value, '我写的', '留下：字还在')
  assert.equal(me.writes().peekDraft(3, 'client').value, '我写的')

  asked = modal(true)
  const attempt = me.writes().leaveAttempt()
  const go = await settleWith(me, me.writes().confirmLeaveWithDrafts(3, attempt))
  assert.deepEqual([go.done, go.out, asked.length], [true, true, 1])
  assert.equal(me.writes().peekDraft(3, 'client'), undefined, '不保存：字不留')
  // 同一次离开的后半段：不再问
  const again = await settleWith(me, me.writes().confirmLeaveWithDrafts(3, attempt))
  assert.deepEqual([again.out, asked.length], [true, 1])
  // 下一次离开：新写的没存上，从头再问
  await me.edit('counterparty'); me.typeInto(me.input(), '丙'); await me.press('Enter'); await me.pass(1000)
  asked = modal(false)
  const next = await settleWith(me, me.writes().confirmLeaveWithDrafts(3))
  assert.deepEqual([next.out, asked.length], [false, 1])
  assert.ok(asked[0].content.includes(t('projects.profileField.counterparty')))
  me.end()
})

run('3 最多等 5 秒：后端不回话，5 秒一到就问', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w)
  w.api.saveProjectProfileField = () => new Promise(() => {})
  const asked = modal(false)
  await me.edit('client'); me.typeInto(me.input(), '新写的')
  const started = Date.now()
  const pending = me.writes().confirmLeaveWithDrafts(3)
  await me.pass(4800)
  assert.equal(asked.length, 0, '5 秒内不问')
  const { done, out } = await settleWith(me, pending)
  assert.deepEqual([done, out, asked.length], [true, false, 1])
  assert.ok(Date.now() - started <= 5200, String(Date.now() - started))
  assert.ok(asked[0].content.includes(t('projects.profileField.client')))
  me.end()
})

run('3 退出应用 / 关窗口：同样再存一次，存不上点名问；留下就不退', async (ctx) => {
  const { w, me, up } = await failed(ctx)
  let asked = modal(false)
  const stay = await settleWith(me, me.writes().confirmQuitWithDrafts())
  assert.deepEqual([stay.out, asked.length, w.db.sent.length], [false, 1, 2])
  assert.ok(asked[0].content.includes(t('projects.profileField.client')))
  up()
  asked = modal(false)
  const saved = await settleWith(me, me.writes().confirmQuitWithDrafts())
  assert.deepEqual([saved.out, asked.length, w.db.fields.client], [true, 0, '我写的'])
  me.end()
})

run('3 所有离开出口都过这一道：关项目（切换器、菜单）、切项目、欢迎页命令、退出', async () => {
  const PAGE = src('pages/project-overview/project-overview.vue')
  const slice = (from, to) => { const i = PAGE.indexOf(from); return PAGE.slice(i, PAGE.indexOf(to, i)) }
  // leaveWorkbench（切项目、关项目都走它）：问过「留在这里」就不跳
  for (const answer of [false, true]) {
    const calls = []
    const methods = new Function('flushDirtyEditors', 'uni', 'confirmLeaveWithDrafts', 'leaveAttempt', 'return {' + slice('    async leaveWorkbench(url, options) {', '    // 「全部项目…」') + '}')(
      async () => ({ failed: 0 }), { showToast() {}, reLaunch: ({ success }) => { calls.push('navigate'); success() } },
      async (pid) => { calls.push('ask:' + pid); return answer }, () => ({}))
    const left = await methods.leaveWorkbench.call({ ...chatOpeningMethods, $refs: {}, projectId: 3, $t: (k) => k }, '/pages/project-overview/project-overview?id=4')
    assert.deepEqual([left, calls], [answer, answer ? ['ask:3', 'navigate'] : ['ask:3']])
  }
  // 切换器「关闭项目」走 leaveWorkbench
  const calls = []
  const close = new Function('return {' + slice('    async closeProjectFromSwitcher() {', '    // 日程') + '}')()
  await close.closeProjectFromSwitcher.call({ leaveWorkbench: async (url) => calls.push(url), runWelcomeCommand: async (id) => calls.push(id) })
  assert.deepEqual(calls, ['/pages/project-list/project-list'])
  // 欢迎页命令：落盘之后同一次离开再过一道
  const flush = new Function('flushDirtyEditors', 'uni', 'confirmLeaveWithDrafts', 'leaveAttempt', 'return {' + slice('    async flushBeforeLeaving(', '    // 当前目录删除前') + '}')(
    async () => ({ failed: 0 }), { showToast() {} }, async () => false, () => ({}))
  assert.equal(await flush.flushBeforeLeaving.call({ projectId: 3, $t: (k) => k }), false)
  assert.match(slice('    async runWelcomeCommand(', '    setShowWelcomeOnStartup('), /this\._leaveAttempt = attempt[\s\S]*flushBeforeLeaving\(attempt\)/)
  // 菜单「关闭项目」
  assert.match(src('pages/project-overview/menuCommands.js'), /case 'closeProject': await this\.leaveWorkbench\('\/pages\/project-list\/project-list'\)/)
  const bridge = src('utils/appMenuBridge.js')
  assert.match(bridge.slice(bridge.indexOf("case 'closeProject':")), /^case 'closeProject':\s*(\/\/[^\n]*\n\s*)*if \(state\.page === 'workbench'\) \{\s*uni\.\$emit\(COMMAND_EVENT, \{ verb: 'closeProject' \}\)/)
  // 退出 / 关窗口：先问没存上的案件信息
  assert.match(src('App.vue'), /confirm: async \(options\) => \(await confirmQuitWithDrafts\(options\)\) && \(options\.offline \|\| confirmProjectExit\(options\)\)/)
})

// ---- 4 ----
run('4 被别处改过：不盖掉，字留着，说「别处已改过」；再存一次、离开前补存都还带原值，仍不盖掉', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w)
  w.setNet('changed')
  await me.edit('client'); me.typeInto(me.input(), '我写的'); await me.press('Enter'); await me.pass(1500)
  assert.equal(w.db.fields.client, COLLEAGUE)
  assert.deepEqual(w.db.sent[0], ['client', '我写的', FILLED.client])
  await me.pass(1500); await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
  assert.deepEqual(noticeText(me, 'client'), { text: '我写的', mark: t('projects.unsaved.conflictMark'), retry: t('projects.unsaved.saveAgain') })
  await me.click(notice(me, 'client').querySelector('.profile-unsaved-retry')); await me.pass(1500)
  assert.deepEqual(w.db.sent.at(-1), ['client', '我写的', FILLED.client], '再存一次仍带原值')
  assert.equal(w.db.fields.client, COLLEAGUE)
  const asked = modal(false)
  const { out } = await settleWith(me, me.writes().confirmLeaveWithDrafts(3))
  assert.equal(out, false)
  assert.deepEqual(w.db.sent.at(-1), ['client', '我写的', FILLED.client], '离开前补存仍带原值')
  assert.equal(w.db.fields.client, COLLEAGUE)
  assert.ok(asked[0].content.includes(t('projects.profileField.client')))
  assert.equal(me.writes().peekDraft(3, 'client').value, '我写的')
  me.end()
})

// ---- 5 ----
run('5 整个过程不写本机存储、不碰剪贴板、不在后台重试', async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w)
  const stored = [], clipped = []
  const real = globalThis.uni.setStorageSync
  globalThis.uni.setStorageSync = (k, v) => { stored.push(JSON.stringify([k, v])); real(k, v) }
  globalThis.uni.setStorage = (o) => stored.push(JSON.stringify(o))
  globalThis.uni.setClipboardData = (o) => { clipped.push(o); o.success?.() }
  const up = down(w)
  for (const key of ['client', 'nextStep']) { await me.edit(key); me.typeInto(me.input(), '只在内存' + key); await me.press('Enter'); await me.pass(1000) }
  me.host.closeLeft(); await me.pass(300); me.host.openLeft(); await me.pass(1500)
  modal(false); await settleWith(me, me.writes().confirmLeaveWithDrafts(3))
  modal(false); await settleWith(me, me.writes().confirmQuitWithDrafts())
  const sent = w.db.sent.length
  await me.pass(120000)
  assert.equal(w.db.sent.length, sent, '不在后台重试')
  assert.deepEqual(stored.filter((s) => s.includes('只在内存')), [])
  const local = window.localStorage ? JSON.stringify({ ...window.localStorage }) : ''
  const session = window.sessionStorage ? JSON.stringify({ ...window.sessionStorage }) : ''
  assert.ok(!local.includes('只在内存') && !session.includes('只在内存'))
  assert.deepEqual(clipped, [])
  up()
  me.end()
  const code = src('components/project-home/profileWrites.js') + src('components/project-home/ProfileHeader.vue')
  assert.doesNotMatch(code, /setStorage|localStorage|sessionStorage|indexedDB|setClipboardData|clipboard/)
})
