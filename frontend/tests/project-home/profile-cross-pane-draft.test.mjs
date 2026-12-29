// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 左栏「下一步」没存上的草稿，中栏同一窗口里标为完成 / 撤销（dev-board#2994）：
// a 完成之后：标签说「未保存」而不是「别处已改过」，「再存一次」存得上；
// b 撤销之后：同上；
// c 重复点完成（第一次的回包丢了），后端回的是别人在这期间写的新下一步：草稿不往前走，再存一次被拒，别人的字不被盖掉；
// d 别的设备改过：再存一次被拒，一直说「别处已改过」。
// 两个真宿主 + 真组件 + 真 store，只假网络与时钟。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { t } from './_overview-mount.mjs'
import { COLLEAGUE, FILLED, LATER, person, quiet, world } from './_slip-matrix.mjs'

const run = (name, fn) => test(name, (ctx) => quiet(() => fn(ctx)))
const hosts = ['workbench', 'homePage']
const notice = (me) => me.home.$('.profile-unsaved[data-unsaved="nextStep"]')
const mark = (me) => notice(me)?.querySelector('.profile-unsaved-mark')?.textContent

/** 左栏把「下一步」改成「我写的」，没存上，收起编辑；中栏还显示「旧的」 */
async function unsavedDraft(ctx, host) {
  const w = world({ tasks: LATER(), fields: { ...FILLED, nextStep: '旧的' } })
  const me = await person(ctx, w, { host })
  const real = w.api.saveProjectProfileField
  w.api.saveProjectProfileField = async (pid, k, v, expected) => { w.db.sent.push([k, v, expected]); throw new Error('network') }
  await me.edit('nextStep'); me.typeInto(me.input(), '我写的'); await me.press('Enter'); await me.pass(1000)
  w.api.saveProjectProfileField = real
  await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
  assert.equal(mark(me), t('projects.unsaved.mark'), host + ' 起点：未保存')
  assert.equal(w.db.fields.nextStep, '旧的')
  return { w, me }
}
async function retry(me) { await me.click(notice(me).querySelector('.profile-unsaved-retry')); await me.pass(1500) }

run('a 中栏标为完成之后：说「未保存」，不说「别处已改过」；再存一次存得上', async (ctx) => {
  for (const host of hosts) {
    const { w, me } = await unsavedDraft(ctx, host)
    await me.click(me.next.$('.next-complete')); await me.pass(1000)
    assert.equal(w.db.fields.nextStep, '', host + ' 已完成')
    assert.equal(mark(me), t('projects.unsaved.mark'), host + ' 标签')
    await retry(me)
    assert.deepEqual([w.db.fields.nextStep, w.db.sent.at(-1), notice(me)], ['我写的', ['nextStep', '我写的', null], null], host)
    me.end()
  }
})

run('b 完成再撤销之后：说「未保存」，不说「别处已改过」；再存一次存得上', async (ctx) => {
  for (const host of hosts) {
    const { w, me } = await unsavedDraft(ctx, host)
    await me.click(me.next.$('.next-complete')); await me.pass(1000)
    await me.click(me.next.$('.next-undo-btn')); await me.pass(1000)
    assert.equal(w.db.fields.nextStep, '旧的', host + ' 已撤销')
    assert.equal(mark(me), t('projects.unsaved.mark'), host + ' 标签')
    await retry(me)
    assert.deepEqual([w.db.fields.nextStep, w.db.sent.at(-1), notice(me)], ['我写的', ['nextStep', '我写的', '旧的'], null], host)
    me.end()
  }
})

run('b 先完成、左栏再写下一步没存上、中栏撤销之后：说「未保存」；再存一次存得上', async (ctx) => {
  for (const host of hosts) {
    const w = world({ tasks: LATER(), fields: { ...FILLED, nextStep: '旧的' } })
    const me = await person(ctx, w, { host })
    await me.click(me.next.$('.next-complete')); await me.pass(300)
    const real = w.api.saveProjectProfileField
    w.api.saveProjectProfileField = async (pid, k, v, expected) => { w.db.sent.push([k, v, expected]); throw new Error('network') }
    await me.edit('nextStep'); me.typeInto(me.input(), '我写的'); await me.press('Enter'); await me.pass(1000)
    w.api.saveProjectProfileField = real
    await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
    assert.equal(me.writes().peekDraft(3, 'nextStep').expected, null, host + ' 草稿的原值是空的')
    await me.click(me.next.$('.next-undo-btn')); await me.pass(1000)
    assert.equal(w.db.fields.nextStep, '旧的', host + ' 已撤销')
    assert.equal(mark(me), t('projects.unsaved.mark'), host + ' 标签')
    await retry(me)
    assert.deepEqual([w.db.fields.nextStep, w.db.sent.at(-1), notice(me)], ['我写的', ['nextStep', '我写的', '旧的'], null], host)
    me.end()
  }
})

/** 重复点完成：任务第一次已经记下（回包丢了），这期间另一台设备写了新的下一步；后端按已有任务原样返回现在的字段 */
function repeatedCompleteReturnsForeign(w) {
  w.api.completeProjectNextStep = async (pid, body) => {
    w.db.sent.push(['complete', body.taskUid])
    w.db.tasks.push({ id: 950, uid: body.taskUid, projectId: 3, title: body.expected, type: 'TODO', status: 'DONE', source: 'next_step' })
    w.db.fields.nextStep = COLLEAGUE; w.db.source.nextStep = 'user'
    return { data: { field: { fieldKey: 'nextStep', label: 'nextStep', fieldValue: COLLEAGUE, source: 'user' }, task: { id: 950, uid: body.taskUid } } }
  }
}

run('c 重复完成回来的是别人的新字：草稿不往前走，再存一次被拒，别人的字还在', async (ctx) => {
  for (const host of hosts) {
    const { w, me } = await unsavedDraft(ctx, host)
    repeatedCompleteReturnsForeign(w)
    await me.click(me.next.$('.next-complete')); await me.pass(1000)
    assert.equal(me.writes().peekDraft(3, 'nextStep').expected, '旧的', host + ' 草稿的原值不动')
    assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + ' 标签')
    await retry(me)
    assert.deepEqual(w.db.sent.at(-1), ['nextStep', '我写的', '旧的'], host + ' 还带原来的原值')
    assert.equal(w.db.fields.nextStep, COLLEAGUE, host + ' 不盖掉')
    assert.equal(me.writes().peekDraft(3, 'nextStep').value, '我写的', host + ' 字还在')
    me.end()
  }
})

run('d 别的设备改过：再存一次被拒，一直说「别处已改过」', async (ctx) => {
  for (const host of hosts) {
    for (const completedFirst of [false, true]) {
      const { w, me } = await unsavedDraft(ctx, host)
      if (completedFirst) { await me.click(me.next.$('.next-complete')); await me.pass(1000) }
      w.db.fields.nextStep = COLLEAGUE; w.db.source.nextStep = 'user'
      me.host.foreground(); await me.pass(1500)
      assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + completedFirst)
      await retry(me)
      assert.equal(w.db.fields.nextStep, COLLEAGUE, host + completedFirst + ' 不盖掉')
      assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + completedFirst + ' 还说别处已改过')
      me.end()
    }
  }
})

/**
 * e 重复完成在路上时，别处写了新的下一步、本页刷新了，他又打开那份留下的字：编辑框里 expected=别人的、base=原来的。
 * 回包回来只是读到了别人的字，不是我们写的：编辑框的 base 不动，「再存一次」/ 收起后再存都还带原来的原值，被拒（复审 P1，dev-board#2994）
 */
async function heldRepeatWhileEditorOpen(ctx, host) {
  const { w, me } = await unsavedDraft(ctx, host)
  let release
  const held = new Promise((r) => { release = r })
  w.api.completeProjectNextStep = async (pid, body) => {
    w.db.sent.push(['complete', body.taskUid])
    await held
    w.db.tasks.push({ id: 950, uid: body.taskUid, projectId: 3, title: body.expected, type: 'TODO', status: 'DONE', source: 'next_step' })
    return { data: { field: { fieldKey: 'nextStep', label: 'nextStep', fieldValue: w.db.fields.nextStep, source: 'user' }, task: { id: 950, uid: body.taskUid } } }
  }
  await me.click(me.next.$('.next-complete')); await me.pass(200)
  assert.deepEqual(w.db.sent.at(-1)[0], 'complete', host + ' 完成已发出')
  w.db.fields.nextStep = COLLEAGUE; w.db.source.nextStep = 'user'
  me.host.foreground(); await me.pass(1500)
  await me.edit('nextStep')
  const h = me.header()
  assert.deepEqual([h.editingKey, h.expected, h.base, h.draft], ['nextStep', COLLEAGUE, '旧的', '我写的'], host + ' 编辑框：expected 是别人的，base 是原来的')
  release(); await me.pass(1000)
  assert.equal(w.db.fields.nextStep, COLLEAGUE, host + ' 回包只是读到的')
  assert.equal(me.header().base, '旧的', host + ' 编辑框的 base 不动')
  assert.equal(me.writes().peekDraft(3, 'nextStep').expected, '旧的', host + ' 草稿的原值不动')
  assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + ' 标签')
  return { w, me }
}

run('e 编辑框开着时重复完成回来别人的字：再存一次还带原来的原值，被拒，别人的字还在', async (ctx) => {
  for (const host of hosts) {
    const { w, me } = await heldRepeatWhileEditorOpen(ctx, host)
    await retry(me)
    assert.deepEqual(w.db.sent.at(-1), ['nextStep', '我写的', '旧的'], host + ' 还带原来的原值')
    assert.equal(w.db.fields.nextStep, COLLEAGUE, host + ' 不盖掉')
    assert.equal(me.writes().peekDraft(3, 'nextStep').value, '我写的', host + ' 字还在')
    assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + ' 还说别处已改过')
    me.end()
  }
})

run('e 编辑框开着时重复完成回来别人的字，先收起再存：草稿还是原来的原值，被拒，别人的字还在', async (ctx) => {
  for (const host of hosts) {
    const { w, me } = await heldRepeatWhileEditorOpen(ctx, host)
    await me.click(me.home.$('.profile-done-btn')); await me.pass(300)
    assert.equal(me.writes().peekDraft(3, 'nextStep').expected, '旧的', host + ' 收起后草稿的原值不动')
    assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + ' 收起后标签')
    await retry(me)
    assert.deepEqual(w.db.sent.at(-1), ['nextStep', '我写的', '旧的'], host + ' 还带原来的原值')
    assert.equal(w.db.fields.nextStep, COLLEAGUE, host + ' 不盖掉')
    assert.equal(me.writes().peekDraft(3, 'nextStep').value, '我写的', host + ' 字还在')
    assert.equal(mark(me), t('projects.unsaved.conflictMark'), host + ' 还说别处已改过')
    me.end()
  }
})
