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
