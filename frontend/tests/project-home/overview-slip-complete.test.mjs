// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 误触矩阵：完成、撤销、不写数据的入口，与三条正常操作。做法见 _slip-matrix.mjs（dev-board#2641）
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { dateKey, world, person, NETS, COLLEAGUE, SLIPS, first, TASKS, LATER, FILLED, done, same, either, table, untouched, EIGHT, LEFT } from './_slip-matrix.mjs'

// ---- 完成 ----
table('主角「标为完成」（任务）', {
  seed: () => ({ tasks: TASKS(), fields: FILLED }),
  act: (me, slip) => first(me, slip, () => me.next.$('.next-complete')),
  ok: ({ db, net }) => either(net, done(db), [1], [], '完成的任务') || (db.tasks.length === 4 ? '' : '任务数变了'),
})
table('行内勾选（任务）', {
  seed: () => ({ tasks: TASKS(), fields: FILLED }),
  act: (me, slip) => first(me, slip, () => me.next.$('[data-row-key="task-2"] .next-check')),
  ok: ({ db, net }) => either(net, done(db), [2], [], '完成的任务'),
})
/**
 * 手填的下一步：要么整件办成（清空、正好记一条已完成的），要么整件没办（原文还在、没有多出来的任务）。
 * 旧服务器上只清空、不记；同事先改了就一个字都不动。
 */
const nextDone = ({ db, net, me }) => {
  const extra = db.tasks.filter((t) => t.source === 'next_step')
  const state = JSON.stringify([db.fields.nextStep, extra.map((t) => [t.title, t.status])])
  if (db.tasks.some((t) => t.source !== 'next_step' && t.status === 'DONE')) return '连带完成了别的任务'
  const finished = '["",[["手填","DONE"]]]', untouched = '["手填",[]]'
  const want = { changed: [JSON.stringify([COLLEAGUE, []])], old404: ['["",[]]'], old405: ['["",[]]'], fail: [untouched, finished], 4010: [untouched, finished], forbidden: [untouched] }[net] || [finished]
  if (!want.includes(state)) return state
  if (new Set(db.sent.filter((x) => x[0] === 'complete').map((x) => x[1])).size > 1) return '换了编号重发'
  return state === untouched && !me.app.toasts.length ? '没办成也没说' : ''
}
const SOME = ['0', '2000', 'fail', 'lost1', 'old404', 'changed', 'forbidden']
for (const host of ['workbench', 'homePage']) {
  const nets = host === 'workbench' ? NETS : SOME
  table(`主角「标为完成」（手填，${host}）`, {
    seed: () => ({ tasks: LATER(), fields: { ...FILLED, nextStep: '手填' } }), props: { host }, nets,
    act: (me, slip) => first(me, slip, () => me.next.$('.next-complete')), ok: nextDone,
  })
  table(`行内勾选（手填，${host}）`, {
    seed: () => ({ tasks: TASKS(), fields: { ...FILLED, nextStep: '手填' } }), props: { host }, nets,
    act: (me, slip) => first(me, slip, () => me.next.$('[data-row-key="next"] .next-check')), ok: nextDone,
  })
}

// ---- 撤销 ----
table('撤销（任务）', {
  seed: () => ({ tasks: TASKS(), fields: FILLED }),
  setup: async (me) => { await me.click(me.next.$('.next-complete')); await me.pass(1500) },
  act: (me, slip) => first(me, slip, () => me.next.$('.next-undo-btn')),
  ok: ({ db, net }) => either(net, done(db), [], [1], '完成的任务'),
})
const undone = ({ db, net, me }) => {
  const state = JSON.stringify([db.fields.nextStep, db.tasks.filter((t) => t.source === 'next_step').length, db.tasks.filter((t) => t.source !== 'next_step' && t.status === 'DONE').length])
  const back = '["手填",0,0]', stays = '["",1,0]'
  // 在新服务器上完成、撤销时换成了旧的：原文照样写回，那条任务它删不掉
  const want = { changed: [JSON.stringify([COLLEAGUE, 1, 0])], old404: ['["手填",1,0]'], old405: ['["手填",1,0]'], fail: [back, stays], 4010: [back, stays], forbidden: [stays] }[net] || [back]
  return !want.includes(state) ? state : state === stays && !me.app.toasts.length ? '没撤成也没说' : ''
}
for (const host of ['workbench', 'homePage']) {
  table(`撤销（手填，${host}）`, {
    seed: () => ({ tasks: LATER(), fields: { ...FILLED, nextStep: '手填' } }), props: { host }, nets: host === 'workbench' ? NETS : SOME,
    setup: async (me) => { await me.click(me.next.$('.next-complete')); await me.pass(1500) },
    act: (me, slip) => first(me, slip, () => me.next.$('.next-undo-btn')), ok: undone,
  })
}
table('旧服务器上完成之后撤销', {
  seed: () => ({ tasks: LATER(), fields: { ...FILLED, nextStep: '手填' } }), nets: ['old404', 'old405'],
  setup: async (me) => { me.setNet('old404'); await me.click(me.next.$('.next-complete')); await me.pass(1500) },
  act: (me, slip) => first(me, slip, () => me.next.$('.next-undo-btn')),
  ok: ({ db }) => same([db.fields.nextStep, db.tasks.length], ['手填', LATER().length], '撤销后'),
})

// ---- 不写数据的入口：无论怎么误触都不许写 ----
for (const [name, seed, target, setup] of [
  ['查看全部', () => ({ tasks: EIGHT(), fields: FILLED }), '.next-tasks .next-view-all'],
  ['收起', () => ({ tasks: EIGHT(), fields: FILLED }), '.next-tasks .next-view-all', async (me) => { await me.click(me.next.$('.next-tasks .next-view-all')); await me.pass(1500) }],
  ['另有 N 件', () => ({ tasks: [...TASKS(), ...TASKS().map((t) => ({ ...t, id: t.id + 10, dueDate: dateKey(0) }))], fields: FILLED }), '.next-hero-peers'],
  ['主角标题（开弹窗）', () => ({ tasks: TASKS(), fields: FILLED }), '.next-hero-title'],
  ['任务行主体（开弹窗）', () => ({ tasks: TASKS(), fields: FILLED }), '.next-task-row .next-row-main'],
  ['添加任务（开弹窗）', () => ({ tasks: TASKS(), fields: FILLED }), '.next-add-task'],
  ['补充案件信息（客户空着）', () => ({ tasks: TASKS(), fields: { ...FILLED, client: '' } }), '.profile-edit-btn'],
  ['补充案件信息（事项类型空着）', () => ({ tasks: TASKS(), fields: { ...FILLED, matterType: '' } }), '.profile-edit-btn'],
  ...['client', 'counterparty', 'openedAt', 'matterType', 'nextStep'].flatMap((key) => [true, false].map((filled) => [
    `字段行 ${key}（${filled ? '有值' : '空着'}）`, () => ({ tasks: TASKS(), fields: { ...FILLED, nextStep: '手填', ...(filled ? {} : { [key]: '' }) }, source: { client: 'ai' } }), `[data-field="${key}"]`,
    async (me) => { await me.click(me.home.$('.profile-edit-btn')); await me.pass(1300); await me.press('Escape'); await me.pass(1300) }])),
]) {
  table(name, { seed, setup, act: (me, slip) => first(me, slip, () => me.$(target) || me.$('.awd-select-trigger')), ok: untouched, nets: ['0'], slips: target.startsWith('.next') ? SLIPS : LEFT })
}
table('错误行的「重试」', {
  seed: () => ({ tasks: TASKS(), fields: { ...FILLED, matterType: '' } }), nets: ['0'],
  setup: async (me) => { me.db.profileFails = true; me.home.vm().refresh(); await me.pass(200); me.db.profileFails = false },
  act: (me, slip) => first(me, slip, () => me.home.$('.awd-inline-error-btn')),
  ok: untouched, slips: LEFT,
})

// ---- 正常操作照常可用 ----
test('照常可用：连着勾完三件，每件隔 1 秒——三件都完成，正好三次写请求', async (ctx) => {
  for (const net of ['0', '300']) {
    const w = world({ tasks: TASKS(), fields: FILLED, net })
    const me = await person(ctx, w)
    for (const id of [2, 3, 4]) { await me.click(me.next.$(`[data-row-key="task-${id}"] .next-check`)); await me.pass(1000) }
    assert.deepEqual([done(w.db), w.db.writes], [[2, 3, 4], ['update:DONE', 'update:DONE', 'update:DONE']])
    me.end()
    // 主角的按钮也一样
    const v = world({ tasks: TASKS(), fields: FILLED, net })
    const you = await person(ctx, v)
    for (let i = 0; i < 3; i++) { await you.click(you.next.$('.next-complete')); await you.pass(1000) }
    assert.deepEqual([done(v.db), v.db.writes.length], [[1, 2, 3], 3])
    you.end()
  }
})

test('照常可用：改完案件信息马上点「标为完成」——改的不丢；主角是任务就完成它，主角是下一步就按「已被更新」中止', async (ctx) => {
  for (const net of ['0', '300', '2000']) {
    const w = world({ tasks: TASKS(), fields: { ...FILLED, nextStep: '旧的' }, net: '0' })
    const me = await person(ctx, w)
    await me.edit('client'); me.typeInto(me.input(), '新客户'); w.db.net = net
    await me.click(me.next.$('.next-complete')); await me.pass(5000)
    assert.deepEqual([w.db.fields.client, done(w.db)], ['新客户', [1]])
    me.end()
    const v = world({ tasks: LATER(), fields: { ...FILLED, nextStep: '旧的' }, net: '0' })
    const you = await person(ctx, v)
    await you.edit('nextStep'); you.typeInto(you.input(), '新的一句'); v.db.net = net
    await you.click(you.next.$('.next-complete')); await you.pass(300 + Number(net) * 4)
    assert.equal(v.db.fields.nextStep, '新的一句')
    assert.equal(v.db.tasks.length, 2)
    assert.match(you.next.$('.next-undo').textContent, /下一步已被更新/)
    assert.equal(you.next.$('.next-hero-title').textContent.trim(), '新的一句')
    // 看清楚了再点：完成的就是新的这句
    await you.pass(1000); await you.click(you.next.$('.next-complete')); await you.pass(9000)
    assert.equal(v.db.fields.nextStep, '')
    assert.equal(v.db.tasks.at(-1).title, '新的一句')
    you.end()
  }
})

test('照常可用：「查看全部」之后隔 1 秒勾新露出的那一行——完成的就是那一行；撤销隔 1.3 秒用键盘照常', async (ctx) => {
  const w = world({ tasks: EIGHT(), fields: FILLED })
  const me = await person(ctx, w)
  await me.click(me.next.$('.next-tasks .next-view-all')); await me.pass(1000)
  await me.click(me.next.$('[data-row-key="task-7"] .next-check')); await me.pass(1000)
  assert.deepEqual([done(w.db), w.db.writes], [[7], ['update:DONE']])
  me.end()
  const v = world({ tasks: TASKS(), fields: FILLED })
  const you = await person(ctx, v)
  window.HTMLElement.prototype.focus.call(you.next.$('.next-complete')); await you.press('Enter')
  await you.pass(1300); await you.press('Enter'); await you.pass(1000)
  assert.deepEqual(done(v.db), [])
  you.end()
})
