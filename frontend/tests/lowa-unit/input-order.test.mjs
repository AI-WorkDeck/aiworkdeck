// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keys and clicks keep the order the user made them (src/composables/zetaOfficeInputOrder.js). The engine side is a
// log here; tests/lowa-e2e/click-then-type.mjs runs the same on the real engine.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createInputOrder, isOrderedInput, movesCaret } from '../../src/composables/zetaOfficeInputOrder.js'
import { clickAndMenu } from '../../src/composables/zetaOfficeEngineMenu.js'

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

test('a menu takes the first click, the cell clicked 250 ms later gets its own confirmation', async () => {
  let answer, now = 0, first = true
  const t = setup({ now: () => now, seen: async count => {
    if (first) { first = false; await new Promise(r => { answer = r }) }
    now += 1100
    // The first press was on the canvas, but only the second reached Writer.
    const arrived = t.log.includes('up@90') ? 1 : 0
    return { success: true, count: arrived, matched: arrived > 0, selected: false, missing: count - arrived }
  } })
  t.click(7); await tick(5); now = 250
  t.click(90); const letter = t.key('n'); answer()
  assert.equal((await letter).success, true)
  assert.deepEqual(t.log, ['down@7', 'up@7', 'down@90', 'up@90', 'n'])
})

test('two quick presses at the same place without leaving the canvas can both report one click', async () => {
  let now = 0
  const t = setup({ now: () => now })
  t.click(7); now = 120; t.click(7)
  assert.deepEqual(t.log, ['down@7', 'up@7', 'down@7', 'up@7'])
  await tick(5); t.order.destroy()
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
    return { success: true, count: arrived, matched: arrived > 0, selected: false, missing: Math.max(0, points.length - (arrived - (count - points.length))) }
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

test('after a lost click the next press owns letters typed before its release', async () => {
  let now = 0, drop = true
  const t = setup({ now: () => now, seen: async count => {
    now += 2100
    return drop ? { success: true, count: 0, missing: count } : { success: true, count, matched: true }
  } })
  t.click(50); await tick(10)
  drop = false
  t.mouse('mousedown', 300); const z = t.type('z')
  t.mouse('mouseup', 300); const j = t.type('j')
  assert.deepEqual(await Promise.all([z, j]), [{ success: true }, { success: true }])
  assert.deepEqual(t.log.slice(-4), ['down@300', 'up@300', 'z', 'j'])
  t.order.destroy()
})

test('the first release arrives after timeout and cannot confirm the next position by count alone', async () => {
  let now = 0
  const t = setup({ now: () => now, seen: async count => {
    now += 2100
    const arrived = t.log.includes('up@400') ? 1 : 0
    return { success: true, count: arrived, missing: count - arrived }
  } })
  t.click(50); t.click(400)
  assert.equal((await t.type('z')).code, 'INPUT_NOT_TAKEN')
  assert.deepEqual(t.log, ['down@50', 'up@50', 'down@400', 'up@400'])
  t.order.destroy()
})

test('host confirmation holds the letter before it can change a slide, and fails closed', async () => {
  const answers = []
  const t = setup({ confirmKey: () => new Promise(resolve => answers.push(resolve)) })
  const first = t.type('m', 300)
  assert.deepEqual(t.log, [])
  t.order.pressMissed(200); answers.shift()(true)
  assert.equal((await first).code, 'INPUT_NOT_TAKEN')
  t.order.caretPlaced()
  const second = t.type('x', 500)
  answers.shift()(false)
  assert.equal((await second).code, 'INPUT_NOT_TAKEN')
  assert.deepEqual(t.log, [])
  t.order.destroy()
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

// ---- a key that landed on a control of the page around (the file list, a button, a box): whose was it?
// the page's own presses: control() and doc() press the left button there; ask() is the key
function around(more = {}) {
  let now = 1000
  const refused = [], told = [], t = setup({ onRefused: x => refused.push(x), clock: () => now, ...more })
  const doc = (at, got = at) => { now = got; t.mouse('mousedown', 9, { timeStamp: at }); t.mouse('mouseup', 9, { timeStamp: at + 1 }) }
  const ask = (name, at, { press = -Infinity, focus = -Infinity, write = true, box = false } = {}) => t.order.askKey({ at, press, focus, box,
    write: write && { action: 'insert_at_cursor', text: name, run: async () => { t.log.push(name); return { success: true } } } }, found => told.push(name + ':' + (found.written ? 'written' : found.lost ? 'lost' : 'theirs') + (found.near ? ':near' : '')))
  return { ...t, refused, told, doc, ask }
}

test('the file list was clicked, then the document, and the first letter still landed on the list: written behind that click, once, before the rest', async () => {
  for (const late of [50, 150, 400]) {
    const t = around()
    t.ask('z', 500, { press: 50 }); await tick(5); assert.deepEqual([t.log, t.told], [[], []], 'the click is not here yet')
    t.doc(500 - late, 560); t.type('w', 600); t.type('a', 650); await tick(20)
    assert.deepEqual(t.log, ['down@9', 'up@9', 'z', 'w', 'a']); assert.deepEqual([t.told, t.refused], [['z:written:near'], []])
  }
})

test('the key may not be written from here (a box has it, the list acted on it): told as lost, never written', async () => {
  const t = around()
  t.ask('z', 500, { press: 100, write: false }); t.doc(300, 560); await tick(20)
  assert.deepEqual(t.told, ['z:lost:near']); assert.ok(!t.log.includes('z'))
})

test('typed where it was meant for: nothing written, nothing said', async () => {
  const t = around()
  t.doc(100); t.ask('a', 500, { press: 300 }) // the document was clicked first, the box after that
  t.ask('b', 520, { press: 300 }); await tick(20); assert.deepEqual(t.told, [], 'another click may be on its way')
  t.doc(900); await tick(5) // made after both keys
  assert.deepEqual(t.told, ['a:theirs:near', 'b:theirs:near']); assert.ok(!t.log.includes('a') && !t.log.includes('b'))
  const u = around(); u.ask('c', 500, { press: 300 }); await tick(1100); assert.deepEqual(u.told, ['c:theirs'])
})

test('a dialog or the find box took the keyboard by itself after the click in the document: its keys are its own', async () => {
  const t = around()
  t.doc(100, 110); t.ask('a', 500, { focus: 300 }); await tick(1100)
  assert.deepEqual(t.told, ['a:theirs:near'])
  const u = around(); u.ask('b', 500, { focus: 300 }); u.doc(280, 520); await tick(20) // the click came here after that
  assert.deepEqual(u.told, ['b:lost:near']); assert.ok(!u.log.includes('b'))
})

test('the times do not say which was first: told, not written', async () => {
  for (const o of [{ press: 496 }, { press: 100, doc: 497 }]) {
    const t = around(); t.ask('z', 500, { press: o.press }); t.doc(o.doc || 498, 560); await tick(20)
    assert.deepEqual(t.told, ['z:lost:near'])
  }
})

test('saving and closing wait for what is held here, for a while', async () => {
  let arrived = false
  const t = setup({ seen: async count => { for (let i = 0; !arrived && i < 200; i++) await tick(5); return { success: true, count: arrived ? count : 0, missing: arrived ? 0 : 1 } } })
  assert.equal(await t.order.emptyBy(Date.now()), true, 'nothing held')
  t.click(7); const typed = t.type('n'); await tick(5)
  assert.equal(await t.order.emptyBy(Date.now() + 60), false); arrived = true
  assert.equal(await t.order.emptyBy(Date.now() + 1000), true); await typed; assert.equal(t.log.at(-1), 'n')
  const u = around(); u.ask('a', 500, { press: 300, box: true }); assert.equal(await u.order.emptyBy(Date.now()), true, 'typed into a box: nothing to wait for')
  u.ask('b', 510, { press: 300 }); assert.equal(await u.order.emptyBy(Date.now()), false); await tick(1100)
})

test('a dialog over there took the press on the document: nothing typed after it is written, until the document or a control is pressed', async () => {
  const t = setup()
  await t.type('a', 100); t.order.pressMissed(200)
  for (const c of 'zwaz') assert.equal((await t.type(c, 210)).refused, true)
  assert.equal((await t.type('b', 190)).success, true, 'typed before that press')
  assert.deepEqual(t.log, ['a', 'b'])
  t.mouse('mousedown', 7, { timeStamp: 300 }); t.mouse('mouseup', 7, { timeStamp: 310 }); await tick(5)
  await t.type('n', 320); assert.equal(t.log.at(-1), 'n')
  t.order.pressMissed(400); t.order.pressMissed(Infinity); await t.type('m', 410); assert.equal(t.log.at(-1), 'm', 'a control was pressed')
  t.order.pressMissed(500); t.order.caretPlaced(); await t.type('o', 510); assert.equal(t.log.at(-1), 'o', 'the program put the caret somewhere')
  t.mouse('mousedown', 9, { timeStamp: 700 }); t.mouse('mouseup', 9, { timeStamp: 710 }); t.order.pressMissed(600); await tick(5)
  await t.type('p', 720); assert.equal(t.log.at(-1), 'p', 'the word of it came after a later press on the document')
})

for (const when of ['during', 'after']) test(`host key first, missed press ${when} failed take-back: name the letter left behind once`, async () => {
  const early = [], refused = []
  let finish
  const t = setup({ takeBack: () => new Promise(resolve => { finish = () => resolve({ success: false }) }),
    onTypedEarly: x => early.push(x), onRefused: x => refused.push(x) })
  t.click(50); await tick(5); await t.type('m', 300); t.host('x', 250, 200)
  if (when === 'during') t.order.pressMissed(200)
  finish(); await tick(5)
  if (when === 'after') t.order.pressMissed(200)
  await tick(5)
  assert.deepEqual([t.log, refused, early], [['down@50', 'up@50', 'm'], ['x'], ['m']])
  t.order.destroy()
})

test('the word of that press comes behind the first letters typed after it: they are taken back and named, never written again', async () => {
  const named = [], stays = [], back = []
  const taking = can => setup({ onRefused: x => named.push(x), onTypedEarly: x => stays.push(x), takeBack: async items => { await tick(20); back.push(...items.map(i => i.text)); return { success: can } } })
  let t = taking(true)
  t.click(5); await tick(5); await t.type('a', 100); await t.type('r', 300)
  t.order.pressMissed(200); t.host('q', 250, 200)
  assert.equal(await t.order.emptyBy(Date.now()), false, 'saving waits for it')
  await tick(1100)
  assert.deepEqual([back.join(''), t.log.filter(x => x === 'r').length, t.log.includes('q'), [...named].sort().join('')], ['r', 1, false, 'qr'])
  assert.equal((await t.type('b', 310)).refused, true)
  // the letter on the page around comes first and has the others taken back already
  named.length = 0; t = taking(true); t.click(5); await tick(5); await t.type('r', 300); t.host('q', 250, 200); t.order.pressMissed(200); await tick(1100)
  assert.deepEqual([t.log.filter(x => x === 'r').length, t.log.includes('q'), [...named].sort().join('')], [1, false, 'qr'])
  // and the document is pressed again before they are dealt with
  named.length = 0; t = taking(true); t.click(5); await tick(5); await t.type('r', 300); t.host('q', 250, 200); t.order.pressMissed(200)
  t.mouse('mousedown', 50, { timeStamp: 900 }); t.mouse('mouseup', 50, { timeStamp: 910 }); const typed = t.type('n', 920); await typed; await tick(1100)
  assert.deepEqual([t.log.filter(x => x === 'r').length, t.log.includes('q'), t.log.at(-1), [...named].sort().join('')], [1, false, 'n', 'qr'])
  // cannot be taken back (a slide): it stays, and it is named
  named.length = 0; t = taking(false); t.click(5); await tick(5); await t.type('m', 300); t.order.pressMissed(200); await tick(40)
  assert.deepEqual([stays, named, t.log.at(-1)], [['m'], [], 'm'])
})

test('a command before it scrolled the document: a waiting click is not made on what is there now, and the user is told', async () => {
  const says = async (run, scrolled) => {
    const told = [], t = setup({ onClickLost: why => told.push(why) }); let end
    const done = run(t, async () => { await new Promise(r => { end = r }); return { success: true, ...(scrolled && { scrolled }) } })
    t.click(100); const typed = t.type('n'); await tick(5); end(); await done
    const refused = !!(await typed).refused
    return [t.log.join(' '), told.join(' '), refused]
  }
  const ways = { search: (t, f) => t.order.search(performance.now(), f), moveCaret: (t, f) => t.order.moveCaret(f), key: (t, f) => { t.keydown('a'); return t.order.run(f, { action: 'undo' }) } }
  for (const [name, run] of Object.entries(ways)) {
    assert.deepEqual(await says(run, true), ['', 'moved', true], name)
    assert.deepEqual(await says(run, false), ['down@100 up@100 n', '', false], name)
  }
  // typed second, handed over first, and that letter scrolled: taken back, and not written anywhere
  const told = [], named = [], t = setup({ onClickLost: why => told.push(why), onRefused: x => named.push(x), takeBack: async () => ({ success: true }) })
  await t.type('z', 500, { success: true, scrolled: true })
  t.mouse('mousedown', 100, { timeStamp: 400 }); t.mouse('mouseup', 100, { timeStamp: 410 }); await tick(20)
  assert.deepEqual([t.log, told, named], [['z'], ['moved'], ['z']])
})

test('a search asked for before the user went back to the document is not made; a press during one waits for its end', async () => {
  const find = (t, at, wait) => t.order.search(at, async () => { t.log.push('found'); if (wait) await wait; return { success: true } })
  const t = setup()
  assert.equal((await find(t, 100)).success, true)
  t.mouse('mousedown', 7, { timeStamp: 190 }); t.mouse('mouseup', 7, { timeStamp: 195 }); await tick(5)
  assert.ok(await find(t, performance.now() + 1000), 'asked for after the press')
  assert.equal(await find(t, 200), null, 'the press was made before it and came here after it')
  const u = setup(); await u.type('a', 300)
  assert.equal(await find(u, 250), null); assert.ok(await find(u, 350))
  u.order.pressMissed(400); assert.equal(await find(u, 380), null); assert.equal((await u.type('b', 410)).refused, true, 'that press is still missing')
  const v = setup(); let end
  const found = find(v, performance.now(), new Promise(r => { end = r })); v.click(7); const typed = v.type('n'); await tick(5)
  assert.deepEqual(v.log, ['found']); end(); await found; await typed
  assert.deepEqual(v.log, ['found', 'down@7', 'up@7', 'n'])
  const r = setup(), found1 = performance.now(); assert.equal(r.order.movedSince(found1), false)
  await tick(2); r.click(7); assert.equal(r.order.movedSince(found1), true, 'what was found is not what is selected now')
  assert.equal(r.order.movedSince(performance.now() + 1), false)
  const w = setup(); find(w, 0, new Promise(() => {})); assert.equal(await w.order.emptyBy(Date.now()), true, 'saving does not wait for a search')
})

test('"Replace all" is always done, and a press made meanwhile waits for its end', async () => {
  assert.ok(movesCaret('find_replace', {}) && movesCaret('goto_bookmark', {}))
  assert.ok(!movesCaret('find_replace', { __agent: true }) && !movesCaret('get_ui_state', {}))
  const t = setup(); let end
  t.click(3); await tick(5)
  const done = t.order.moveCaret(async () => { t.log.push('replace'); await new Promise(r => { end = r }); t.log.push('selected'); return { success: true } })
  t.click(70); const typed = t.type('n'); await tick(5)
  assert.deepEqual(t.log, ['down@3', 'up@3', 'replace'])
  assert.equal(await t.order.emptyBy(Date.now()), false, 'saving waits for the letter')
  end(); assert.equal((await done).success, true); await typed
  assert.deepEqual(t.log, ['down@3', 'up@3', 'replace', 'selected', 'down@70', 'up@70', 'n'])
})

test('a command that moves the caret and timed out is still in front: the press waits until the engine answers', async () => {
  let back; const answers = new Promise(r => { back = r })
  const t = setup({ seen: async count => { if (!count) await answers; return { success: true, count, selected: false } } })
  const done = t.order.moveCaret(async () => ({ success: false, outcomeUnknown: true }))
  t.click(70); await tick(5); assert.deepEqual(t.log, [])
  back(); await done; await tick(5); assert.deepEqual(t.log, ['down@70', 'up@70'])
})

// ---- the engine's own right-button menu: drawn in the canvas, and it takes the click that closes it ----
// A page 80 by 60 squares; a menu at columns 20-45, rows 10-40, white with a frame and two lines of text.
function picture({ menu = false, caret = false, selected = false } = {}) {
  const width = 800, height = 600, data = new Uint8ClampedArray(width * height * 4).fill(255)
  const fill = (x0, y0, x1, y1, v) => { for (let y = y0; y < y1; y++) for (let x = x0; x < x1; x++) data.fill(v, (y * width + x) * 4, (y * width + x) * 4 + 3) }
  if (selected) fill(0, 450, 700, 500, 120)
  if (caret) fill(190, 90, 192, 104, 0)
  if (menu) { fill(200, 100, 460, 410, 255); fill(200, 100, 460, 101, 150); fill(200, 409, 460, 410, 150); fill(200, 100, 201, 410, 150); fill(459, 100, 460, 410, 150); fill(230, 120, 300, 130, 60); fill(230, 300, 330, 310, 60) }
  return { width, height, data }
}
const at = (x, y) => ({ x: x / 800, y: y / 800 })
test('a click while the engine\'s menu was open: next to it, on an item, or it cannot be told', () => {
  const before = picture({ selected: true }), open = picture({ menu: true, caret: true }), after = picture()
  const where = (x, y, more = {}) => clickAndMenu({ before, open, after, at: at(x, y), ...more })
  assert.equal(where(100, 50), 'outside'); assert.equal(where(600, 250), 'outside')
  assert.equal(where(300, 470), 'outside', 'on what was selected until the right button went down')
  assert.equal(where(300, 86), 'outside', 'the table row right above it')
  assert.equal(where(260, 125), 'item'); assert.equal(where(400, 250), 'item', 'an empty part of an item')
  assert.equal(where(197, 102), '', 'right next to its frame, where the caret is')
  assert.equal(where(100, 50, { after: open }), '', 'still open')
  assert.equal(where(100, 50, { open: picture({ caret: true }) }), '', 'there was none')
  assert.equal(where(100, 50, { before: null }), '', 'no picture')
})
// the menu takes the first click after the right button; every later one arrives
function withMenu(x, taken = 1) {
  let shown = false, releases = 0, asked = 0
  const s = setup({ picture: () => picture({ menu: shown }), seen: async (count) => { asked++; if (asked > 1) shown = false; releases = Math.max(releases, count - taken); return { success: true, count: releases, selected: false, missing: count - releases } } })
  s.canvas.getBoundingClientRect = () => ({ left: 0, top: 0, width: 800, height: 600 })
  s.mouse('mousedown', 210, { button: 2, buttons: 2 }); shown = true
  return { ...s, press: (o) => { s.mouse('mousedown', x, { clientY: 250, ...o }); s.mouse('mouseup', x, { clientY: 250, ...o }) }, arrives: () => { taken = 0 } }
}
// Both presses were made before the letter and handed over after it. The second one may come in while the letter is being
// taken back, and may take the place of the first.
for (const [what, x, detail] of [['the second of a double click', 7, 2], ['a click elsewhere', 90, 1]]) for (const slow of [0, 40]) for (const gap of [0, 10, 100]) {
  test(`a letter ahead of two clicks, ${what}, ${gap} ms apart, taken back in ${slow} ms: behind both, once`, async () => {
    const t = setup({ takeBack: async () => { if (slow) await tick(slow); return { success: true } } })
    t.type('z', 400); await tick(2); t.log.length = 0
    t.mouse('mousedown', 7, { timeStamp: 100 }); t.mouse('mouseup', 7, { timeStamp: 105 }); if (gap) await tick(gap)
    t.mouse('mousedown', x, { timeStamp: 250, detail }); t.mouse('mouseup', x, { timeStamp: 255, detail })
    t.type('j', 500); await tick(900)
    assert.match(t.log.join(' '), new RegExp(`up@${x}${detail > 1 ? 'x2' : ''} z j$`))
    t.order.destroy()
  })
}

test('next to the engine\'s menu: the click is made again, and what was typed is behind it', async () => {
  const s = withMenu(600)
  s.press()
  const typed = s.type('z'); await tick(200); s.arrives()
  assert.deepEqual(await typed, { success: true }); assert.deepEqual(s.log.slice(-5), ['down@600', 'up@600', 'down@600', 'up@600', 'z'])
  s.order.destroy()
})
test('on an item of the engine\'s menu: typing goes on, and the click is not made again', async () => {
  const s = withMenu(300)
  s.press()
  assert.deepEqual(await s.type('z'), { success: true }); assert.deepEqual(s.log.slice(-3), ['down@300', 'up@300', 'z'])
  s.order.destroy()
})
test('next to the engine\'s menu with Shift, or after a key closed it: refused, nothing is written', async () => {
  const s = withMenu(600)
  s.press({ shiftKey: true })
  assert.equal((await s.type('z')).code, 'INPUT_NOT_TAKEN'); assert.ok(!s.log.includes('z')); s.order.destroy()
  const t = withMenu(600)
  t.keydown('Escape'); t.press()
  assert.equal((await t.type('z')).code, 'INPUT_NOT_TAKEN'); assert.ok(!t.log.includes('z')); t.order.destroy()
})

test('placing the caret does not turn a timed-out release into the next click', async () => {
  let now = 0, arrived = 0
  const t = setup({ now: () => now, seen: async count => {
    now += 2100
    return { success: true, count: arrived, missing: count - arrived }
  } })
  t.click(50); await tick(10)
  t.order.caretPlaced()
  arrived = 1; t.click(400)
  assert.equal((await t.type('z')).code, 'INPUT_NOT_TAKEN')
  assert.ok(!t.log.includes('z'))
  t.order.destroy()
})

test('a host answer can precede a missed press on another channel', async () => {
  const t = setup({ confirmKey: async () => true })
  const p = t.type('m', 150)
  await tick(120); t.order.pressMissed(100)
  assert.equal((await p).code, 'INPUT_NOT_TAKEN')
  assert.deepEqual(t.log, [])
  t.order.destroy()
})

test('a disconnected host cannot confirm a pending slide key or break the next one', async () => {
  let fail = true
  const t = setup({ confirmKey: async () => { if (fail) throw Error('transport closed'); return { ordered: true } } })
  assert.equal((await t.type('m')).code, 'INPUT_NOT_TAKEN')
  fail = false
  const old = t.type('x')
  t.order.cancelChecks()
  assert.equal((await old).code, 'INPUT_NOT_TAKEN')
  assert.equal((await t.type('z')).success, true)
  assert.deepEqual(t.log, ['z'])
  t.order.destroy()
})

test('a failed press reply on a detached frame does not throw or affect unrelated messages', async () => {
  const { webviewTransport, iframeTransport } = await import('../../src/composables/useZetaOfficeWebview.js')
  const fail = () => { throw Error('detached') }
  for (const t of [webviewTransport({ send: fail }), iframeTransport({ contentWindow: { postMessage: fail } })]) {
    assert.doesNotThrow(() => t.send({ type: 'press-checked' }))
    assert.throws(() => t.send({ type: 'other' }), /detached/)
  }
  await webviewTransport({ send: async () => fail() }).send({ type: 'press-checked' })
})

test('a matching press must belong to the same document window, and a mismatch yields before polling again', async () => {
  const { readFileSync } = await import('node:fs')
  const { runInNewContext } = await import('node:vm')
  const source = readFileSync(process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
  const leaf = (X, Width) => ({ getPosSize: () => ({ X, Y: 0, Width, Height: 600 }), getWindows: () => [] })
  const side = leaf(0, 200), doc = leaf(200, 780), bar = leaf(980, 20)
  const root = { ...leaf(0, 1000), getWindows: () => [side, doc, bar], convertPointToPixel: () => ({ X: 96 }) }
  const ctrl = { getViewData: () => '', getFrame: () => ({ getComponentWindow: () => root, getContainerWindow: () => root }) }
  let waits = 0
  const ctx = {
    ctrl, mouseClickHandler: { controller: ctrl }, leftReleasesSeen: 1, releasedPress: null,
    isWriterDoc: () => true, readNativeCaretRect: () => true, caretWindowCache: { path: [doc] },
    css: { util: { MeasureUnit: {} } }, zetajs: { sameUnoObject: (a, b) => a === b },
    pressSelectionStays: () => false, setTimeout: (resolve, ms) => { waits += ms; resolve() },
  }
  const clicks = source.slice(source.indexOf('function clicksOnDocument('), source.indexOf('function installMouseClickTracking('))
  const get = source.match(/async get_click_seen\(p\) \{[\s\S]*?\n  \},/)[0]
  const seen = runInNewContext(clicks + '({ ' + get + ' }).get_click_seen', ctx)
  const check = async (source, x, target) => {
    ctx.releasedPress = { source, x, y: 40 }
    return (await seen({ count: 1, points: [{ x: target / 1000, y: 0.04, h: 0.6, verify: true }] })).matched
  }
  assert.equal(await check(doc, 15, 215), true)
  assert.equal(waits, 0)
  assert.equal(await check(doc, 15, 515), false)
  assert.ok(waits >= 100)
  assert.equal(await check(side, 15, 215), false)
  assert.equal(await check(bar, 5, 985), false)
  assert.equal(await check(doc, 15, 217), false)
})

test('one late receipt cannot prove two overlapping presses after a timeout', async () => {
  let now = 0, arrived = 0
  const t = setup({ now: () => now, seen: async count => {
    now += 2100
    return { success: true, count: arrived, matched: arrived >= count, missing: count - arrived }
  } })
  t.canvas.getBoundingClientRect = () => ({ left: 0, top: 0, width: 800, height: 600 })
  t.click(50); await tick(10); t.order.caretPlaced()
  arrived = 1; t.click(50)
  assert.equal((await t.type('z')).code, 'INPUT_NOT_TAKEN')
  arrived = 2; t.click(50)
  assert.equal((await t.type('x')).success, true)
  t.order.destroy()
})

test('retrying a refused click at the same place does not require the lost release to arrive', async () => {
  let now = 0, arrived = 0
  const t = setup({ now: () => now, seen: async count => {
    now += 2100
    return { success: true, count: arrived, matched: arrived >= count, missing: count - arrived }
  } })
  t.canvas.getBoundingClientRect = () => ({ left: 0, top: 0, width: 800, height: 600 })
  t.click(50)
  assert.equal((await t.type('z')).code, 'INPUT_NOT_TAKEN')
  arrived = 1; t.click(50)
  assert.equal((await t.type('x')).success, true)
  t.order.destroy()
})

test('switching or deactivating refuses every unsent key, including ordinary and host keys', async () => {
  const waiting = [], refused = []
  const t = setup({ onWaiting: w => waiting.push(w.keys), onRefused: text => refused.push(text) })
  let release
  t.order.hold(new Promise(resolve => { release = resolve }))
  const x = t.type('X', 100)
  t.host('Y', 150, undefined)
  t.order.cancelChecks()
  t.order.caretPlaced()
  release()
  assert.equal((await x).code, 'INPUT_NOT_TAKEN')
  assert.deepEqual(refused, ['Y'])
  assert.deepEqual(waiting, [true, false])
  assert.deepEqual(t.log, [])
  await t.type('Z', 250)
  assert.deepEqual(t.log, ['Z'])
  t.order.destroy()
})

test('each slide key needs its own ordered answer without a burst delay or waiting flash', async () => {
  const waiting = [], queries = []
  const t = setup({ confirmKey: async at => { queries.push(at); return { ordered: true } }, onWaiting: w => waiting.push(w) })
  for (const at of [10, 110, 296, 546]) {
    const key = t.type('x', at)
    await Promise.resolve()
    assert.equal(t.log.length, queries.length)
    assert.ok((await key).success)
  }
  assert.deepEqual(queries, [10, 110, 296, 546])
  assert.deepEqual(waiting, [])
  t.order.destroy()
})

test('after a mask ate a press only a verified new press releases typing, including while held', async () => {
  const t = setup({ seen: async (count, points) => {
    assert.equal(points.at(-1).verify, true)
    return { success: true, count, matched: true }
  } })
  t.order.requirePress()
  t.order.caretPlaced()
  assert.equal((await t.type('old')).refused, true)
  t.mouse('mousedown', 7)
  const a = t.type('z')
  assert.deepEqual(t.log, ['down@7'])
  t.mouse('mouseup', 7)
  await a
  await t.type('w')
  assert.deepEqual(t.log, ['down@7', 'up@7', 'z', 'w'])
})

test('a queued host key refused on switch reports the initiating document', async () => {
  const errors = []
  const t = setup({ onRefused: (...args) => errors.push(args) })
  t.order.hostKey({ action: 'insert_at_cursor', text: 'k', at: 90, press: 70, documentGeneration: 'a', run: () => assert.fail() })
  t.order.cancelChecks()
  t.order.loaded()
  await tick()
  assert.deepEqual(errors, [['k', 'a']])
})

test('late pressMissed after second letter takes back written key and refuses queued letters', async () => {
  for (const canTakeBack of [true, false]) {
    const refused = [], early = [], written = []
    let docText = ''
    const t = setup({
      takeBack: async items => {
        if (!canTakeBack) return { success: false }
        for (const item of items) docText = docText.slice(0, -item.text.length)
        return { success: true }
      },
      onRefused: text => refused.push(text),
      onTypedEarly: text => early.push(text),
    })
    const write = (ch, at) => {
      t.keydown(ch, at)
      return t.order.run(async () => { docText += ch; written.push(ch); return { success: true } }, { action: 'insert_at_cursor', text: ch })
    }
    // User clicked modal backdrop at t=100; 2nd letter 'r' arrives at guest at t=120 before pressMissed(100) arrives.
    await write('r', 120)
    assert.equal(docText, 'r')
    // 1st letter 'q' arrives as hostKey (pressed at 110 after backdrop click at 100), then pressMissed(100) arrives late.
    t.order.hostKey({ action: 'insert_at_cursor', text: 'q', at: 110, press: 100, run: async () => { docText += 'q'; return { success: true } } })
    const a = write('a', 130)
    t.order.pressMissed(100)
    const q2 = write('q', 140)
    await Promise.all([a, q2])
    await tick(30)
    if (canTakeBack) {
      assert.equal(docText, '', 'taken-back letter must not remain in old position')
      assert.ok(refused.join('').includes('r'), 'taken-back letter must be named as refused')
      assert.deepEqual(early, [])
    } else {
      assert.deepEqual(early, ['r'], 'when take-back is unavailable (Impress), early letter must be reported')
    }
    assert.equal((await q2).code, 'INPUT_NOT_TAKEN')
    assert.equal((await a).code, 'INPUT_NOT_TAKEN')
    t.order.destroy()
  }
})

test('search or moveCaret that scrolls the viewport drops a held click and notifies moved', async () => {
  for (const mode of ['search', 'moveCaret']) {
    const lost = []
    let release
    const t = setup({ onClickLost: why => lost.push(why) })
    const op = mode === 'search'
      ? t.order.search(10, () => new Promise(r => { release = () => r({ success: true, scrolled: true }) }))
      : t.order.moveCaret(() => new Promise(r => { release = () => r({ success: true, scrolled: true }) }))
    t.mouse('mousedown', 100, 100)
    t.mouse('mouseup', 100, 100)
    release()
    await op
    await tick(30)
    assert.equal(t.log.filter(x => x.startsWith('down@')).length, 0, `${mode}: held click must not replay onto scrolled viewport`)
    assert.deepEqual(lost, ['moved'], `${mode}: must notify user that click was lost due to scroll`)
    t.order.destroy()
  }
})

test('office_thread viewShown detects viewport scroll in Writer, Calc, and Impress', async () => {
  const { readFileSync } = await import('node:fs')
  const { runInNewContext } = await import('node:vm')
  const source = readFileSync(process.env.OFFICE_THREAD_SOURCE || new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
  const viewShownSrc = source.match(/function viewShown\(\) \{[\s\S]*?\r?\n\}/)?.[0]
  assert.ok(viewShownSrc, 'viewShown function must exist in office_thread.js')
  const makeCtx = (kind, state) => {
    const ctx = {
      isWriterDoc: () => kind === 'writer',
      isCalcDoc: () => kind === 'calc',
      isImpressDoc: () => kind === 'impress',
      ctrl: {
        getViewData: () => state.viewData,
        getVisibleRange: () => state.range,
        getCurrentPage: () => ({ getPropertyValue: () => state.page }),
        getPropertyValue: k => k === 'ZoomValue' ? state.zoom : state.offset,
      },
    }
    return runInNewContext(viewShownSrc + '; viewShown', ctx)
  }
  const writerState = { viewData: '100;100;0;0;1000;2000;0;100' }
  const writerView = makeCtx('writer', writerState)
  const wBefore = writerView()
  writerState.viewData = '100;100;0;1500;1000;3500;0;100'
  assert.notEqual(writerView(), wBefore, 'Writer scroll must change viewShown')

  const calcState = { range: { Sheet: 0, StartColumn: 0, StartRow: 0 }, zoom: 100 }
  const calcView = makeCtx('calc', calcState)
  const cBefore = calcView()
  calcState.range = { Sheet: 0, StartColumn: 0, StartRow: 14 }
  assert.notEqual(calcView(), cBefore, 'Calc scroll must change viewShown')

  const impressState = { page: 1, offset: { X: 0, Y: 0 }, zoom: 100 }
  const impressView = makeCtx('impress', impressState)
  const iBefore = impressView()
  impressState.page = 2
  assert.notEqual(impressView(), iBefore, 'Impress slide change must change viewShown')
})
