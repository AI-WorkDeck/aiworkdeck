// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 项目概览：本机服务断开时改的案件信息（dev-board#2954）。真组件 + 真 store，只假网络、时钟与桌面壳的健康信号。
// 现象：断开时把「客户」从 X 改成 XY，没存上；恢复后框里仍是 XY，不提示、不补存；关项目不拦，重开又回到 X。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { world, person, FILLED, quiet, blur } from './_slip-matrix.mjs'
import { t } from './_overview-mount.mjs'

const STORE = 'awd_profile_drafts_v1'

/** 桌面壳的本机服务健康信号（host.backend） */
function health() {
  const listeners = new Set()
  let now = { state: 'healthy', ok: true }
  return {
    api: { getHealth: async () => now, onHealthChanged(fn) { listeners.add(fn); return () => listeners.delete(fn) } },
    say(next) { now = next; for (const fn of [...listeners]) fn(next) },
  }
}
/** 服务断开时改一格、离开输入框 */
async function editWhileDown(me, key, value) {
  me.setNet('down')
  await me.edit(key)
  me.typeInto(me.input(), value)
  await blur()
  await me.pass(1500)
}
const mark = (me, key) => me.home.$(`[data-unsaved="${key}"]`)
const recover = async (me, h) => { me.setNet('0'); h.say({ state: 'starting', ok: false }); h.say({ state: 'healthy', ok: true }); await me.pass(1500) }

for (const key of ['client', 'nextStep']) {
  const label = t('projects.profileField.' + key)

  test(`${label}：断开时没存上，框旁写明没保存（编辑时与收起后都写）`, (ctx) => quiet(async () => {
    const w = world({ fields: { ...FILLED, nextStep: key === 'nextStep' ? '旧的一句' : '' } })
    const h = health()
    const me = await person(ctx, w, { backend: h.api })
    try {
      await editWhileDown(me, key, '甲乙')
      assert.notEqual(w.db.fields[key], '甲乙', '断开时不该存进去')
      assert.ok(mark(me, key), '编辑时没有「未保存」标记')
      await me.click(me.home.$('.profile-done-btn'))
      await me.pass(300)
      const row = mark(me, key)
      assert.ok(row, '收起后没有「未保存」标记')
      assert.match(row.closest('.profile-field').textContent, /甲乙/, '收起后看不到没存上的字')
      const stored = me.storage[STORE]
      assert.ok(stored && JSON.stringify(stored).includes('甲乙'), '没存上的字没有留在本机存储里：' + JSON.stringify(stored))
    } finally { me.end() }
  }))

  test(`${label}：服务恢复后自动补存，标记消失`, (ctx) => quiet(async () => {
    const w = world({ fields: { ...FILLED, nextStep: key === 'nextStep' ? '旧的一句' : '' } })
    const h = health()
    const me = await person(ctx, w, { backend: h.api })
    try {
      await editWhileDown(me, key, '甲乙')
      await recover(me, h)
      assert.equal(w.db.fields[key], '甲乙', '恢复后没有补存')
      assert.equal(mark(me, key), null, '存上了还写着未保存')
    } finally { me.end() }
  }))
}

test('客户：网络恢复（online）也补存', (ctx) => quiet(async () => {
  const w = world({ fields: { ...FILLED } })
  const me = await person(ctx, w, {})
  try {
    await editWhileDown(me, 'client', '甲乙')
    me.setNet('0')
    window.dispatchEvent(new window.Event('online'))
    await me.pass(1500)
    assert.equal(w.db.fields.client, '甲乙')
  } finally { me.end() }
}))

/** 基线 X（甲），他改成 XY（甲乙），断开期间别处改成 XZ（甲丙） */
async function conflictAfterRecovery(ctx, { collapse = false } = {}) {
  const w = world({ fields: { ...FILLED } })
  const h = health()
  const me = await person(ctx, w, { backend: h.api })
  await editWhileDown(me, 'client', '甲乙')
  if (collapse) { await me.click(me.home.$('.profile-done-btn')); await me.pass(300) }
  w.db.fields.client = '甲丙'; w.db.source.client = 'user'
  await recover(me, h)
  assert.equal(w.db.fields.client, '甲丙', '恢复后静默覆盖了别处的修改')
  if (collapse) { await me.click(mark(me, 'client')); await me.pass(1500) }
  assert.ok(me.home.$('.profile-use-mine') && me.home.$('.profile-keep-theirs'), '没有让他选')
  assert.match(me.home.$('.profile-conflict').textContent, /甲丙/, '没给他看别处改成了什么')
  return { w, me }
}

test('冲突：恢复后不覆盖，选「用我的」才写入 XY', (ctx) => quiet(async () => {
  const { w, me } = await conflictAfterRecovery(ctx)
  try {
    await me.click(me.home.$('.profile-use-mine'))
    await me.pass(1500)
    assert.equal(w.db.fields.client, '甲乙')
    assert.equal(mark(me, 'client'), null)
  } finally { me.end() }
}))

test('冲突：选「保留现在的」，库里留 XZ，草稿丢弃', (ctx) => quiet(async () => {
  const { w, me } = await conflictAfterRecovery(ctx, { collapse: true })
  try {
    await me.click(me.home.$('.profile-keep-theirs'))
    await me.pass(1500)
    assert.equal(w.db.fields.client, '甲丙')
    assert.equal(mark(me, 'client'), null)
    assert.equal(me.writes().peekDraft(3, 'client'), undefined)
    assert.doesNotMatch(JSON.stringify(me.storage[STORE] || []), /甲乙/)
  } finally { me.end() }
}))

/** 离开工作台前的检查。choose：弹窗里点哪个（true = 仍然离开） */
async function leave(me, choose) {
  const modals = []
  globalThis.uni.showModal = (o) => { modals.push(o); setTimeout(() => (o.success || (() => {}))({ confirm: choose, cancel: !choose }), 0) }
  const run = me.writes().confirmLeaveWithDrafts(3)
  await me.pass(5000)
  return { ok: await run, modals }
}

test('离开：服务又通了就先存上，不问', (ctx) => quiet(async () => {
  const w = world({ fields: { ...FILLED } })
  const me = await person(ctx, w, {})
  try {
    await editWhileDown(me, 'client', '甲乙')
    me.setNet('0')
    const { ok, modals } = await leave(me, false)
    assert.equal(ok, true)
    assert.equal(modals.length, 0)
    assert.equal(w.db.fields.client, '甲乙')
  } finally { me.end() }
}))

test('离开：存不上时点名是哪一栏，「留在这里」不走，「仍然离开」走且字不丢，重开后补存', (ctx) => quiet(async () => {
  const w = world({ fields: { ...FILLED } })
  const me = await person(ctx, w, {})
  let saved
  try {
    await editWhileDown(me, 'client', '甲乙')
    const stay = await leave(me, false)
    assert.equal(stay.ok, false, '选了留下还是离开了')
    assert.equal(stay.modals.length, 1)
    assert.match(stay.modals[0].content, new RegExp(t('projects.profileField.client')), '没说是哪一栏')
    const go = await leave(me, true)
    assert.equal(go.ok, true, '服务一直不恢复时走不了')
    saved = JSON.parse(JSON.stringify(me.storage))
  } finally { me.end() }
  // 关掉应用、服务恢复后再打开：本机存储还在，字补存上去
  w.setNet('0')
  const again = await person(ctx, w, { storage: saved })
  try {
    await again.pass(1500)
    assert.equal(w.db.fields.client, '甲乙', '重开后没有补存')
  } finally { again.end() }
}))

test('工作台离开的两个出口都过离开检查', () => {
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  for (const name of ['async leaveWorkbench(', 'async flushBeforeLeaving(']) {
    const i = page.indexOf(name)
    const body = page.slice(i, page.indexOf('\n    },', i))
    assert.match(body, /confirmLeaveWithDrafts\(/, name + ' 没有检查没存上的案件信息')
  }
})
