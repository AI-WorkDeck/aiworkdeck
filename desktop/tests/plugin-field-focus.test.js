// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3203: a click into a plugin page's field while the app is busy can leave the page without the focus, and
// then nothing typed goes into the field. preload.js focuses the field again. Here its rules;
// plugin-field-focus.electron.cjs shows the fault itself and that this ends it.
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const source = fs.readFileSync(path.join(__dirname, '../preload/preload.js'), 'utf8')

function page({ main = false } = {}) {
  const on = { window: {}, document: {} }, timers = []
  const p = { now: 0, has: false, focused: 0, timers }
  const body = { tagName: 'BODY' }
  p.field = { isConnected: true, closest: () => p.field, blur() {}, focus() { p.focused++; p.has = true; document.activeElement = p.field } }
  p.button = { closest: () => null }
  const document = p.document = { body, activeElement: body, hasFocus: () => p.has, addEventListener: (t, f) => { on.document[t] = f } }
  const window = { addEventListener: (t, f) => { on.window[t] = f } }
  vm.runInNewContext(source, {
    window, document, URL, console, performance: { now: () => p.now }, setTimeout: (f, ms) => timers.push([p.now + ms, f]),
    process: { isMainFrame: main, argv: [], platform: 'darwin' },
    require: () => ({ contextBridge: { executeInMainWorld() {}, exposeInMainWorld() {} }, ipcRenderer: { on() {}, send() {}, invoke: async () => null, sendSync() {} }, webUtils: {} }),
  })
  p.on = on
  p.fire = (type, e = {}) => (on.window[type] || on.document[type])({ isTrusted: true, ...e })
  p.press = (el, o) => p.fire('mousedown', { composedPath: () => [el], ...o })
  p.pass = ms => { const end = p.now + ms; for (const [at, f] of timers.splice(0).sort((a, b) => a[0] - b[0])) if (at <= end) { p.now = at; f() } else timers.push([at, f]); p.now = end }
  return p
}

test('the field that was clicked gets the focus the page was not given', () => {
  const p = page(); p.press(p.field); p.pass(10)
  assert.equal(p.focused, 1)
  p.has = false; p.document.activeElement = p.document.body; p.pass(200)
  assert.equal(p.focused, 2, 'also when it is taken away a moment later')
})

test('a page that has the focus is left alone', () => {
  const p = page(); p.has = true; p.press(p.field); p.pass(2000); p.fire('keydown')
  assert.equal(p.focused, 0)
})

test('once the pointer has left, only a key that arrives here brings it back', () => {
  const p = page(); p.press(p.field); p.fire('mouseout', { relatedTarget: null }); p.pass(2000)
  assert.equal(p.focused, 0, 'the user may have clicked elsewhere')
  p.fire('keydown'); assert.equal(p.focused, 1)
})

test('not for a button, not for a click by a script, not over another choice of the page, not in the main window', () => {
  const p = page()
  p.press(p.button); p.pass(2000); p.fire('keydown'); assert.equal(p.focused, 0)
  p.press(p.field, { isTrusted: false }); p.pass(2000); p.fire('keydown'); assert.equal(p.focused, 0)
  p.press(p.field); p.document.activeElement = { tagName: 'INPUT' }; p.pass(2000); p.fire('keydown'); assert.equal(p.focused, 0)
  assert.equal(page({ main: true }).on.window.mousedown, undefined)
})
