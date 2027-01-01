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
    e.preventDefault = () => { e.defaultPrevented = true }
    e.stopImmediatePropagation = () => { stopped = true }
    for (const f of capture[e.type] || []) { f(e); if (stopped) return e }
    for (const f of own[e.type] || []) f(e)
    if (e.type !== 'mousemove') log.push(e.type.slice(5) + '@' + e.clientX + (e.detail > 1 ? 'x' + e.detail : ''))
    for (const f of up[e.type] || []) f(e)
    return e
  }
  let time = 0
  const mouse = (type, x, o = {}) => canvas.dispatchEvent({ type, isTrusted: true, timeStamp: time += 20, clientX: x, clientY: 5, button: 0, buttons: 1, detail: 1, ...o })
  const click = (x, detail = 1) => { mouse('mousedown', x, { detail }); mouse('mouseup', x, { detail }) }
  const keydown = (key, at) => { for (const f of capture.keydown || []) f({ type: 'keydown', isTrusted: true, key, timeStamp: at ?? (time += 20) }) }
  return { canvas, log, mouse, click, keydown }
}
function setup({ seen, ...more } = {}) {
  const p = page()
  let releases = 0
  const order = createInputOrder({ canvas: p.canvas, clickSeen: seen || (async count => ({ success: true, count: releases = Math.max(releases, count), selected: false })), ...more })
  const gates = []
  const key = (name, wait = false) => order.run(async () => {
    p.log.push(name)
    if (wait) await new Promise(r => gates.push(r))
    return { success: true }
  })
  // a real key: the keydown, then the command it causes. at: when it was pressed
  const type = (name, at, result = { success: true }) => { p.keydown(name, at); return order.run(async () => { p.log.push(name); return result }, { action: 'insert_at_cursor', text: name }) }
  const host = (name, at, press = -Infinity) => order.hostKey({ action: 'insert_at_cursor', text: name, at, press, run: async () => { p.log.push(name); return { success: true } } })
  return { ...p, order, key, type, host, open: () => gates.shift()() }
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
  const t = setup({ seen: async () => ({ success: true, count: 0, selected: true, missing: 0 }) })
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

// ---- the page keeps the keyboard, and no press is left half done ----
test('a held press takes the keyboard to the document when something else had it', async () => {
  const p = page(); let focused = false, asked = 0
  p.canvas.ownerDocument.hasFocus = () => focused
  const order = createInputOrder({ canvas: p.canvas, clickSeen: async count => ({ success: true, count }), onPressHeld: () => { asked++ } })
  let open; order.run(() => new Promise(r => { open = () => r({ success: true }) }))
  // what a browser does with a press nobody cancelled: the page gets the keyboard
  const down = p.mouse('mousedown', 7); if (!down.defaultPrevented) focused = true
  p.mouse('mouseup', 7); await tick(5)
  assert.equal(focused, true); assert.ok(asked >= 2, 'asked again once the page has the keyboard')
  open(); await tick(10); assert.deepEqual(p.log, ['down@7', 'up@7'])
})

test('released outside the window: the next click is whole, and so is the lost one', async () => {
  const t = setup()
  t.key('a', true); t.mouse('mousedown', 1); t.mouse('mousedown', 300); t.mouse('mouseup', 300); await tick(2); t.open(); await tick(10)
  assert.deepEqual(t.log.filter(x => x !== 'a').slice(-2), ['down@300', 'up@300'])
  assert.equal(t.log.filter(x => x.startsWith('down')).length, t.log.filter(x => x.startsWith('up')).length)
  const u = setup()
  u.key('a', true); u.mouse('mousedown', 1); u.mouse('mousemove', 50, { buttons: 0 }); u.key('n'); await tick(2); u.open(); await tick(10)
  assert.deepEqual(u.log, ['a', 'down@1', 'up@1', 'n'])
})

test('a click on the text that never reaches Writer: keys are refused, selected text or not, until a click arrives', async () => {
  let now = 0, arrived = 0, dead = true
  const p = page()
  const order = createInputOrder({ canvas: p.canvas, now: () => now, clickSeen: async (count, points = []) => {
    now += 220
    if (!dead) arrived = Math.max(arrived, count)
    return { success: true, count: arrived, selected: false, missing: Math.max(0, points.length - (arrived - (count - points.length))) }
  } })
  const key = name => order.run(async () => { p.log.push(name); return { success: true } })
  p.click(7)
  assert.equal((await key('n')).code, 'INPUT_NOT_TAKEN')
  assert.ok(now >= 2000 && now < 4000, 'asked for about two seconds, not once')
  assert.equal((await key('m')).code, 'INPUT_NOT_TAKEN', 'the rest of the word does not go to the old place either')
  dead = false; now += 5000; p.click(9)
  assert.equal((await key('o')).success, true)
  assert.deepEqual(p.log.filter(x => /^[nmo]$/.test(x)), ['o'])
})

test('a click that arrives late lets the keys through', async () => {
  let now = 0
  const t = page(); let calls = 0
  const order = createInputOrder({ canvas: t.canvas, now: () => now, clickSeen: async count => { now += 220; return ++calls < 4 ? { success: true, count: 0, missing: 1 } : { success: true, count, missing: 0 } } })
  t.click(7)
  assert.equal((await order.run(async () => ({ success: true }))).success, true)
})

test('the page changed size while a click waited: it is not replayed somewhere else, and the user is told', async () => {
  const p = page(), lost = []; let width = 800
  p.canvas.getBoundingClientRect = () => ({ left: 0, top: 0, width, height: 600 })
  const order = createInputOrder({ canvas: p.canvas, clickSeen: async count => ({ success: true, count }), onClickLost: why => lost.push(why) })
  let open; order.run(() => new Promise(r => { open = () => r({ success: true }) }))
  p.click(7); const n = order.run(async () => { p.log.push('n'); return { success: true } })
  width = 500; open()
  assert.equal((await n).code, 'INPUT_NOT_TAKEN'); assert.deepEqual(p.log, []); assert.deepEqual(lost, ['moved'])
  p.click(9); assert.equal((await order.run(async () => ({ success: true }))).success, true)
})

test('the host is told while a click waits, so a reload can say it was lost', async () => {
  const p = page(), waiting = []
  const order = createInputOrder({ canvas: p.canvas, clickSeen: async count => ({ success: true, count }), onWaiting: w => waiting.push(w.click) })
  p.click(3); await tick(5); assert.deepEqual(waiting, [])
  let open; order.run(() => new Promise(r => { open = () => r({ success: true }) }))
  p.click(90); assert.deepEqual(waiting, [true])
  open(); await tick(10); assert.deepEqual(waiting, [true, false])
})

test('keys typed while a dragged selection is being moved wait for the move', async () => {
  const t = setup(); let done
  t.order.hold(new Promise(r => { done = r })); t.key('n'); await tick(5)
  assert.deepEqual(t.log, [])
  done(); await tick(5); assert.deepEqual(t.log, ['n'])
})

// ---- from the press to the engine's answer is one thing (dev-board#3203)
test('pressed, typed, released: the keys come after the click', async () => {
  const t = setup()
  t.mouse('mousedown', 7); t.type('z'); t.type('j'); t.type('a'); await tick(5)
  assert.deepEqual(t.log, ['down@7'])
  t.mouse('mouseup', 7); await tick(10)
  assert.deepEqual(t.log, ['down@7', 'up@7', 'z', 'j', 'a'])
})

test('a waiting click whose release comes 300 ms after its press: keys typed in between come after it', async () => {
  const t = setup()
  t.key('a', true); t.mouse('mousedown', 7); t.type('z'); await tick(2); t.open(); await tick(20)
  assert.deepEqual(t.log, ['a', 'down@7'])
  t.type('b'); await tick(280); assert.deepEqual(t.log, ['a', 'down@7'])
  t.mouse('mouseup', 7); await tick(10)
  assert.deepEqual(t.log, ['a', 'down@7', 'up@7', 'z', 'b'])
})

test('the button stays down: after the limit the keys are refused, never written, and the next click works', async () => {
  let skip = 0
  const t = setup({ now: () => Date.now() + skip })
  t.mouse('mousedown', 7); skip = 4950
  const z = t.type('z')
  assert.equal((await z).code, 'INPUT_NOT_TAKEN'); assert.equal((await t.type('j')).code, 'INPUT_NOT_TAKEN')
  t.mouse('mouseup', 7); await tick(10); assert.deepEqual(t.log, ['down@7', 'up@7'])
  t.click(90); await t.type('k'); assert.equal(t.log.at(-1), 'k')
})

test('the engine cannot tell whether the click was on the text and something is selected: asked again, then refused', async () => {
  let now = 0, asked = 0
  const t = setup({ now: () => now, seen: async () => { asked++; now += 220; return { success: true, count: 0, selected: true } } })
  t.click(7)
  assert.equal((await t.type('z')).code, 'INPUT_NOT_TAKEN'); assert.ok(asked > 5, 'asked ' + asked); assert.ok(!t.log.includes('z'))
})

// ---- the key was handed over first although the click was made first
const taking = (ok = true) => { const asked = []; return { asked, takeBack: async items => { asked.push(items.map(i => i.text).join('')); return { success: ok } } } }
test('clicked first, typed second, handed over the other way round: the keys go behind the click', async () => {
  const k = taking(), t = setup(k)
  t.type('z', 110); t.type('j', 130); await tick(2)
  t.mouse('mousedown', 7, { timeStamp: 100 }); t.mouse('mouseup', 7, { timeStamp: 105 }); t.type('a', 150); await tick(20)
  assert.deepEqual(k.asked, ['zj'])
  assert.deepEqual(t.log, ['z', 'j', 'down@7', 'up@7', 'z', 'j', 'a'])
})

test('typed first over the selection, then clicked elsewhere: what was typed stays', async () => {
  const k = taking(), early = [], t = setup({ ...k, onTypedEarly: x => early.push(x) })
  t.type('z', 90); await tick(2); t.mouse('mousedown', 7, { timeStamp: 100 }); t.mouse('mouseup', 7, { timeStamp: 105 }); await tick(10)
  t.type('q', 120); await tick(10)
  assert.deepEqual(k.asked, []); assert.deepEqual(early, []); assert.deepEqual(t.log, ['z', 'down@7', 'up@7', 'q'])
  const u = setup(k); u.key('a', true); u.type('z', 90); u.mouse('mousedown', 7, { timeStamp: 100 }); u.mouse('mouseup', 7, { timeStamp: 105 }); await tick(2); u.open(); await tick(10)
  assert.deepEqual(k.asked, [], 'nor while the engine was busy'); assert.deepEqual(u.log, ['a', 'z', 'down@7', 'up@7'])
})

test('those keys cannot be taken back: they stay, they are named, and the click still counts', async () => {
  const k = taking(false), early = [], t = setup({ ...k, onTypedEarly: x => early.push(x) })
  t.type('z', 110); await tick(2); t.mouse('mousedown', 7, { timeStamp: 100 }); t.mouse('mouseup', 7, { timeStamp: 105 }); t.type('a', 150); await tick(20)
  assert.deepEqual(early, ['z']); assert.deepEqual(t.log, ['z', 'down@7', 'up@7', 'a'])
})

test('a key that wrote nothing is not taken back', async () => {
  const k = taking(), t = setup(k)
  t.type('z', 110, { success: false }); await tick(2); t.mouse('mousedown', 7, { timeStamp: 100 }); t.mouse('mouseup', 7, { timeStamp: 105 }); await tick(10)
  assert.deepEqual(k.asked, [])
})

// ---- a key that landed on the page around the document
test('the first letter landed on the page around: written behind the click, in front of the letters typed after it', async () => {
  const refused = [], t = setup({ onRefused: x => refused.push(x) })
  t.mouse('mousedown', 3, { timeStamp: 10 }); t.mouse('mouseup', 3, { timeStamp: 20 }); await tick(5)
  t.host('z', 130, 50) // a menu over there was clicked at 50, so the document must have been clicked after that
  await tick(20); assert.deepEqual(t.log, ['down@3', 'up@3'], 'the click is not here yet')
  t.mouse('mousedown', 90, { timeStamp: 100 }); t.type('h', 150); t.mouse('mouseup', 90, { timeStamp: 140 }); await tick(20)
  assert.deepEqual(t.log.slice(2), ['down@90', 'up@90', 'z', 'h']); assert.deepEqual(refused, [])
})

test('it comes when the letters typed after it are written already: they are taken back and all go in order', async () => {
  const k = taking(), t = setup(k)
  t.mouse('mousedown', 90, { timeStamp: 100 }); t.mouse('mouseup', 90, { timeStamp: 110 }); await tick(5)
  t.type('h', 150); await tick(5); t.host('z', 130, 50); t.type('a', 170); await tick(20)
  assert.deepEqual(k.asked, ['h']); assert.deepEqual(t.log, ['down@90', 'up@90', 'h', 'z', 'h', 'a'])
})

test('the document was not clicked before that key, or the times do not say: not written, and named', async () => {
  const refused = [], t = setup({ onRefused: x => refused.push(x) })
  t.mouse('mousedown', 3, { timeStamp: 10 }); t.mouse('mouseup', 3, { timeStamp: 20 }); await tick(5)
  t.host('z', 130, 50); await tick(1100)
  assert.deepEqual(refused, ['z'])
  t.mouse('mousedown', 90, { timeStamp: 200 }); t.mouse('mouseup', 90, { timeStamp: 210 }); await tick(5); t.host('q', 203, 50); await tick(20)
  assert.deepEqual(refused, ['z', 'q']); assert.ok(!t.log.includes('z') && !t.log.includes('q'))
})
