// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: what the workbench page says about a key that landed on one of its controls (src/utils/hostKeyOwner.js).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createHostPressWatch, keyAtControl } from '../../src/utils/hostKeyOwner.js'

const tick = (ms = 0) => new Promise(r => setTimeout(r, ms))
function win() {
  const on = {}
  return { on, document: { activeElement: null }, addEventListener: (t, f) => { (on[t] ||= []).push(f) }, removeEventListener: (t, f) => { on[t] = on[t].filter(x => x !== f) },
    say(type, o = {}) { for (const f of [...(on[type] || [])]) f({ type, isTrusted: true, timeStamp: performance.now(), target: {}, ...o }) } }
}

test('a press, a key that moves the keyboard, and the keyboard moved by the program are told apart', async () => {
  const w = win(), frame = {}, watch = createHostPressWatch(w, el => el === frame)
  w.say('pointerdown', { isTrusted: false }); assert.deepEqual(watch.times(), { press: 0, focus: 0 }, 'made by a script')
  w.say('pointerdown', { timeStamp: performance.now() - 200 }); w.say('focus')
  const clicked = watch.times(); assert.ok(Math.abs(Date.now() - 200 - clicked.press) < 20 && !clicked.focus, 'when it was pressed, not when it came')
  await tick(20); w.say('keydown'); w.say('focus'); assert.ok(watch.times().press > clicked.press && !watch.times().focus, 'Tab')
  await tick(20); w.say('focus', { target: frame }); w.document.activeElement = frame; w.say('focus', { target: w }); assert.equal(watch.times().focus, 0, 'the document itself')
  w.document.activeElement = {}; w.say('focus', { target: w }); assert.ok(Date.now() - watch.times().focus < 20, 'by itself')
  watch.stop(); assert.ok(Object.values(w.on).every(l => !l.length))
})

test('boxes keep their text, a button and a handled key are not written elsewhere', () => {
  const at = (tagName, o = {}, key = 'z', defaultPrevented = false) => keyAtControl({ key, defaultPrevented, target: { tagName, closest: s => s.split(', ').includes(tagName.toLowerCase()), ...o } })
  for (const box of [at('TEXTAREA'), at('INPUT', { type: 'text' }), at('SELECT'), at('DIV', { isContentEditable: true })]) assert.ok(box.box)
  assert.ok(at('INPUT', { type: 'password' }).secret && !at('INPUT', { type: 'checkbox' }).box && !at('BUTTON').box)
  assert.ok(at('BUTTON', {}, 'Enter').used && at('BUTTON', {}, ' ').used && !at('BUTTON').used && !at('UNI-VIEW', {}, 'Enter').used)
  assert.ok(at('UNI-VIEW', {}, 'Delete', true).used)
})
