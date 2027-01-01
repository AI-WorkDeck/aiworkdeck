// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { createPlanUsage, describePlanUsage, shortDuration } from '../../src/utils/planUsage.js'

const MIN = 60_000, NOW = 1_798_700_000_000
const five = { usedPercent: 42.4, minutes: 300, resetsAt: NOW + 215 * MIN }
const week = { usedPercent: 81, minutes: 10080, resetsAt: NOW + 3 * 1440 * MIN }
const reply = (...windows) => ({ ok: true, usage: { 'chatgpt-plan': windows } })
const plain = text => text.replace(/[\s\u00a0\u202f]+/g, '')

test('没有数字、或都过了恢复时间：什么都不显示，不放空条', () => {
  for (const none of [null, [], [{ ...five, resetsAt: NOW - 1 }]]) assert.equal(describePlanUsage(none, { now: NOW }), null)
})

test('条上画用得最多的那一段，到 80% 起标出来', () => {
  const view = describePlanUsage([five, week], { now: NOW })
  assert.deepEqual([view.percent, view.near, view.rows.length], ['81%', true, 2])
  assert.equal(plain(view.rows[0].name), '5小时')
  assert.equal(plain(view.rows[0].left), '3小时35分钟')
  assert.equal(describePlanUsage([{ ...five, usedPercent: 79.4 }], { now: NOW }).near, false)
  assert.equal(describePlanUsage([{ usedPercent: 0, minutes: null, resetsAt: null }], { now: NOW }).percent, '0%')
})

test('剩余时间只写两档，跟着界面语言走', () => {
  assert.equal(shortDuration(215 * MIN, 'en-US'), '3h 35m')
  assert.equal(shortDuration(1, 'en-US'), '1m')
  assert.equal(shortDuration((2 * 1440 + 61) * MIN, 'en-US'), '2d 1h')
  for (const locale of ['ar-SA', 'de-DE', 'el-GR', 'es-ES', 'fr-FR', 'hi-IN', 'id-ID', 'it-IT', 'ja-JP', 'ko-KR', 'ms-MY', 'nl-NL', 'pt-BR', 'ru-RU', 'th-TH', 'tr-TR', 'vi-VN', 'zh-TW']) {
    assert.ok(describePlanUsage([five, week], { now: NOW, locale }).rows.every(row => row.name && row.left && row.percent), locale)
  }
})

test('不用套餐时不问；读到后 10 分钟内不再问；换走就清掉', async () => {
  let at = NOW, asked = 0
  const usage = createPlanUsage({ now: () => at, ask: async () => { asked++; return reply(five) } })
  await usage.tick(false); assert.equal(asked, 0)
  await usage.tick(true); assert.deepEqual(usage.state.windows, [five])
  at += 9 * MIN; await usage.tick(true); assert.equal(asked, 1)
  at += MIN; await usage.tick(true); assert.equal(asked, 2)
  await usage.tick(false); assert.equal(usage.state.windows, null)
  await usage.tick(true); assert.equal(asked, 3)
})

test('读不到：不显示，隔 1、2、4、8、10 分钟再试', async () => {
  let at = NOW, tries = []
  const usage = createPlanUsage({ now: () => at, ask: () => { tries.push((at - NOW) / MIN); throw new Error('没有这个方法') } })
  for (let i = 0; i <= 35; i++, at += MIN) await usage.tick(true)
  assert.deepEqual(tries, [0, 1, 3, 7, 15, 25, 35])
  assert.equal(usage.state.windows, null)
})

test('正在问的时候换走账户：回来的数字不算数', async () => {
  let done
  const usage = createPlanUsage({ now: () => NOW, ask: () => new Promise(resolve => { done = resolve }) })
  const asking = usage.tick(true)
  await new Promise(setImmediate)
  await usage.tick(false); done(reply(five)); await asking
  assert.equal(usage.state.windows, null)
})
