// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keys and clicks keep the order the user made them (src/composables/zetaOfficeInputOrder.js). The engine side is a
// log here; tests/lowa-e2e/click-then-type.mjs runs the same on the real engine.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createInputOrder, isOrderedInput } from '../../src/composables/zetaOfficeInputOrder.js'

const tick = (ms = 0) => new Promise(r => setTimeout(r, ms))
class Node extends EventTarget {
  constructor(parent) { super(); this.parent = parent; this.seen = [] }
}
function page() {
  const win = new Node(), canvas = new Node(win)
  win.MouseEvent = class { constructor(type, o) { Object.assign(this, o, { type }) } }
  canvas.ownerDocument = { defaultView: win }
  const log = [], capture = {}, own = {}, up = {}
  win.addEventListener = (t, f, c) => { ((c ? capture : up)[t] ||= []).push(f) }
  win.removeEventListener = () => {}
  canvas.addEventListener = (t, f) => { (own[t] ||= []).push(f) }
  canvas.removeEventListener = () => {}
  canvas.dispatchEvent = e => {
    let stopped = false
    e.target = canvas
    e.preventDefault = () => {}
    e.stopImmediatePropagation = () => { stopped = true }
    for (const f of capture[e.type] || []) { f(e); if (stopped) return }
    for (const f of own[e.type] || []) f(e)
    if (e.type !== 'mousemove') log.push(e.type.slice(5) + '@' + e.clientX + (e.detail > 1 ? 'x' + e.detail : ''))
    for (const f of up[e.type] || []) f(e)
  }
  const mouse = (type, x, o = {}) => canvas.dispatchEvent({ type, isTrusted: true, clientX: x, clientY: 5, button: 0, buttons: 1, detail: 1, ...o })
  const click = (x, detail = 1) => { mouse('mousedown', x, { detail }); mouse('mouseup', x, { detail }) }
  return { canvas, log, mouse, click }
}
function setup({ seen } = {}) {
  const p = page()
  let releases = 0
  const order = createInputOrder({ canvas: p.canvas, clickSeen: seen || (async count => ({ success: true, count: releases = Math.max(releases, count), selected: false })) })
  const gates = []
  const key = (name, wait = false) => order.run(async () => {
    p.log.push(name)
    if (wait) await new Promise(r => gates.push(r))
    return { success: true }
  })
  return { ...p, order, key, open: () => gates.shift()() }
}

test('which commands are ordered: the user\'s keys and toolbar, not reads and not the AI', () => {
  assert.ok(isOrderedInput('insert_at_cursor', { text: 'a' }) && isOrderedInput('ui_command', { name: 'bold' }))
  assert.ok(isOrderedInput('get_selection', { clipboard: true }))
  assert.ok(!isOrderedInput('insert_at_cursor', { __agent: true }) && !isOrderedInput('get_cursor_rect', {}) && !isOrderedInput('get_selection', {}))
})

test('nothing pending: keys and clicks go through at once', () => {
  const t = setup()
  t.key('a'); assert.deepEqual(t.log, ['a'])
  const u = setup(); u.click(3); assert.deepEqual(u.log, ['down@3', 'up@3'])
})

test('a click made while a key is unanswered waits for it, and the next key waits for the click', async () => {
  const t = setup()
  t.key('shift-up', true); t.click(7); t.key('n'); t.key('m')
  await tick(5)
  assert.deepEqual(t.log, ['shift-up'])
  t.open(); await tick(10)
  assert.deepEqual(t.log, ['shift-up', 'down@7', 'up@7', 'n', 'm'])
})

test('keys typed behind an unanswered click wait for the answer', async () => {
  let answer
  const t = setup({ seen: count => new Promise(r => { answer = () => r({ success: true, count, selected: true }) }) })
  t.click(7); t.key('n'); await tick(5)
  assert.deepEqual(t.log, ['down@7', 'up@7'])
  answer(); await tick(5)
  assert.equal(t.log.at(-1), 'n')
})

test('double click and drag stay together; the rest of a drag still held goes straight through', async () => {
  const t = setup()
  t.key('a', true); t.click(7); t.click(7, 2); await tick(2); t.open(); await tick(10)
  assert.deepEqual(t.log, ['a', 'down@7', 'up@7', 'down@7x2', 'up@7x2'])
  const u = setup()
  u.key('a', true); u.mouse('mousedown', 1); u.mouse('mousemove', 20); await tick(2); u.open(); await tick(10)
  assert.deepEqual(u.log, ['a', 'down@1'])
  u.mouse('mousemove', 30); u.mouse('mouseup', 40)
  assert.deepEqual(u.log, ['a', 'down@1', 'up@40'])
})

test('the click never arrived and something is selected: the keys are refused, not written over it', async () => {
  let now = 0
  const p = page()
  const order = createInputOrder({ canvas: p.canvas, now: () => now, clickSeen: async () => { now += 4000; return { success: true, count: 0, selected: true } } })
  p.click(7)
  const r = await order.run(async () => { p.log.push('n'); return { success: true } })
  assert.equal(r.code, 'INPUT_NOT_TAKEN'); assert.ok(!p.log.includes('n'))
})

test('a quick answer without the click (scrollbar, ruler) lets the keys through', async () => {
  const t = setup({ seen: async () => ({ success: true, count: 0, selected: true }) })
  t.click(7); assert.equal((await t.key('n')).success, true)
})

test('the engine is gone: waiting keys are answered and the mouse works again', async () => {
  const t = setup({ seen: async () => ({ success: false }) })
  t.click(7); assert.equal((await t.key('n')).code, 'INPUT_NOT_TAKEN')
  await t.key('m'); await tick(5); t.click(9)
  assert.ok(t.log.includes('down@9'))
})

test('a key that timed out still counts as ahead of the click until the engine answers', async () => {
  const answers = []
  const t = setup({ seen: count => new Promise(r => answers.push(() => r({ success: true, count, selected: false }))) })
  t.order.run(async () => ({ success: false, outcomeUnknown: true })); await tick(2)
  t.click(7); await tick(5)
  assert.deepEqual(t.log, [])
  answers.shift()(); await tick(5)
  assert.deepEqual(t.log, ['down@7', 'up@7'])
})
