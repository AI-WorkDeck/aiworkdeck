// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 退出时的确认等待期（dev-board#2954 复审 A-1）：等「对方」存完的那几秒里他又在「客户」里写了字。
// 这段字要么被点名问到，要么退出被拦下；不能一声不响地 ACK 退出。他明确选了「不保存，离开」的，照旧放行。
// 真组件 + 真 profileWrites + 真退出守卫（utils/desktopQuitGuard.js），只假网络与时钟；确认段的接法照 App.vue。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { t } from './_overview-mount.mjs'
import { FILLED, TASKS, person, quiet, world } from './_slip-matrix.mjs'

const run = (name, fn) => test(name, (ctx) => quiet(() => fn(ctx)))

/** 每一栏的保存由测试手动收尾：outcome 'hang' 一直不回，'fail' 100ms 后失败，'ok' 立刻落库 */
function controlled(w, outcome) {
  const pending = new Map()
  const real = w.api.saveProjectProfileField
  w.api.saveProjectProfileField = (pid, k, v, expected) => {
    const how = outcome[k] || 'ok'
    if (how === 'ok') return real(pid, k, v, expected)
    w.db.sent.push([k, v, expected])
    if (how === 'fail') return new Promise((_, reject) => setTimeout(() => reject(new Error('network')), 100))
    return new Promise((resolve, reject) => pending.set(k, {
      ok: () => resolve(real(pid, k, v, expected)),
      fail: () => reject(new Error('network')),
    }))
  }
  return pending
}
function modal(answer) {
  const asked = []
  globalThis.uni.showModal = (o) => { asked.push(o); o.success({ confirm: answer, cancel: !answer }) }
  return asked
}
async function settleWith(me, promise, ms = 20000) {
  let out, done = false, waited = 0
  promise.then((v) => { out = v; done = true })
  while (!done && waited < ms) { await me.pass(50); waited += 50 }
  return { done, out, waited }
}

/**
 * 复审给的顺序：「对方」已提交、还在存；他退出；第一段保存等满 1.5 秒进入确认段（App.vue 此时放开浮层）；
 * 他打开「客户」写字、光标留在框里；「对方」存成；客户那一笔在最后一次保存里一直不回 / 失败。
 * typeDuring：'wait' 在确认段的补存等待里写；'after' 在补存判定之后、版本确认里写（只剩最后一道保存能兜住）。
 */
async function quitWhileTyping(ctx, { client, answer, typeDuring = 'wait' }) {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { host: 'workbench' })
  const pending = controlled(w, { counterparty: 'hang', client })
  await me.edit('counterparty'); me.typeInto(me.input(), 'first')
  await me.press('Enter'); await me.pass(300)
  assert.ok(pending.has('counterparty'), '「对方」在途')

  const typeClient = async () => { await me.edit('client'); me.typeInto(me.input(), '确认等待期里写的') }
  const writes = me.writes()
  const quit = me.app.load('utils/desktopQuitGuard.js')
  const asked = modal(answer)
  const stages = []
  const guard = quit.createDesktopQuitGuard({
    prepare: async () => ({ ready: true }),
    abort: async () => ({ paused: 0 }),
    flush: quit.flushQuitWorkbenches,
    confirm: async (options) => (await writes.confirmQuitWithDrafts(options)) && (typeDuring === 'after' ? (await typeClient(), true) : true),
    progress: async (stage) => { stages.push(stage) },
    errorText: (key) => key,
  })
  const reply = guard.prepare()
  await me.pass(1600)
  assert.deepEqual(stages, ['pausing', 'saving', 'confirming'], '已进入确认段')
  if (typeDuring === 'wait') await typeClient()
  pending.get('counterparty').ok()
  const { done, out } = await settleWith(me, reply)
  assert.ok(done, '守卫给了回答')
  const sentClient = w.db.sent.filter(([k]) => k === 'client')
  return { w, me, out, asked, sentClient, pending }
}

for (const client of ['hang', 'fail']) {
  run(`A-1 确认等待期里写的字（最后一笔${client === 'hang' ? '一直不回' : '失败'}）：点名问到；选「留在这里」不退`, async (ctx) => {
    const { me, out, asked, sentClient } = await quitWhileTyping(ctx, { client, answer: false })
    assert.equal(out.ok, false, '没有一声不响地放行退出：' + JSON.stringify(out))
    assert.equal(asked.length, 1, '点名问了一次')
    assert.ok(asked[0].content.includes(t('projects.profileField.client')), '点到「客户」：' + asked[0].content)
    assert.ok(sentClient.length >= 1 && sentClient[0][1] === '确认等待期里写的', '新写的字发出去存过')
    me.end()
  })

  run(`A-1 确认等待期里写的字（最后一笔${client === 'hang' ? '一直不回' : '失败'}）：选「不保存，离开」照旧放行`, async (ctx) => {
    const { me, out, asked } = await quitWhileTyping(ctx, { client, answer: true })
    assert.equal(asked.length, 1)
    assert.deepEqual(out, { ok: true }, '明确丢掉的字不再拦退出')
    me.end()
  })

  run(`A-1 补存判定之后才写的字（最后一笔${client === 'hang' ? '一直不回' : '失败'}）：最后一道保存不再无条件放行`, async (ctx) => {
    const { me, out, asked, sentClient } = await quitWhileTyping(ctx, { client, answer: true, typeDuring: 'after' })
    assert.equal(asked.length, 0, '判定时还没有没存上的，不问')
    assert.ok(sentClient.length >= 1, '最后一道保存把新写的字发出去了')
    assert.equal(out.ok, false, '存不上就拦下这次退出：' + JSON.stringify(out))
    assert.equal(out.error, 'saveFailedProfile')
    me.end()
  })
}

run('A-1 最后一道保存全存上了：照常放行', async (ctx) => {
  const { me, out, asked, w } = await quitWhileTyping(ctx, { client: 'ok', answer: false, typeDuring: 'after' })
  assert.deepEqual([out, asked.length, w.db.fields.client], [{ ok: true }, 0, '确认等待期里写的'])
  me.end()
})

/**
 * 复审第三轮 A-1-R2：「客户」此前没存上（留下了 A，框已收起）；退出确认段补存 A 时他又打开「客户」，A 被还原进框，
 * 他接着写成 B。单行框最后一下的 input 被 uni 节流掉了，B 只在输入框里（同 overview-slip-overlap.test.mjs 的 lastKey）。
 * A 随后存成：B 不能因为「还原后没动过」的旧标记被跳过。
 * when：'round' B 在补存等待里写（「对方」那一笔一直不回，到期限时再收一轮）；'final' 在补存判定之后、最后一道保存之前写。
 */
for (const when of ['round', 'final']) run(`A-1-R2 还原的没存上的字被他改了、input 还没送到（${when === 'round' ? '补存等待里' : '最后一道之前'}）：照样收走，不一声不响地退出`, async (ctx) => {
  const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { host: 'workbench' })
  const outcome = { client: 'fail', counterparty: 'fail' }
  const pending = controlled(w, outcome)
  for (const [key, text] of [['client', 'A'], ['counterparty', 'C']]) {
    await me.edit(key); me.typeInto(me.input(), text)
    await me.press('Enter'); await me.pass(1000)
  }
  await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
  assert.deepEqual(['client', 'counterparty'].map((k) => me.writes().peekDraft(3, k)?.value), ['A', 'C'], '两格都留下了没存上的字')

  outcome.client = outcome.counterparty = 'hang'
  const writes = me.writes()
  const quit = me.app.load('utils/desktopQuitGuard.js')
  const asked = modal(false)
  const typeB = () => { me.input().value = 'B' } // 最后一下的 input 被节流，只在框里
  const guard = quit.createDesktopQuitGuard({
    prepare: async () => ({ ready: true }), abort: async () => ({ paused: 0 }), flush: quit.flushQuitWorkbenches,
    confirm: async (options) => (await writes.confirmQuitWithDrafts(options)) && (when === 'final' ? (typeB(), true) : true),
    progress: async () => {}, errorText: (key) => key,
  })
  const reply = guard.prepare()
  await me.pass(100)
  assert.ok(pending.has('client') && pending.has('counterparty'), '确认段在补存 A、C')
  await me.edit('client')
  assert.equal(me.input().value, 'A', '再打开时还原 A')
  pending.get('client').ok(); await me.pass(300)
  assert.equal(w.db.fields.client, 'A', 'A 存成了')
  if (when === 'round') typeB() // 「对方」那一笔到期限也没回：期限一到再收一轮
  else pending.get('counterparty').ok()
  const { done, out } = await settleWith(me, reply)
  assert.ok(done, '守卫给了回答')
  assert.equal(out.ok, false, '没有一声不响地放行退出：' + JSON.stringify(out))
  if (when === 'round') {
    assert.equal(asked.length, 1, '点名问了')
    assert.ok(asked[0].content.includes(t('projects.profileField.client')))
  } else assert.equal(out.error, 'saveFailedProfile')
  assert.ok(w.db.sent.some(([k, v]) => k === 'client' && v === 'B'), 'B 发出去存过：' + JSON.stringify(w.db.sent))
  me.end()
})
