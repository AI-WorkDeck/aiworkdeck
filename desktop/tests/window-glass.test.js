// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The see-through window (dev-board#2764): where it exists, and every reason to be solid.
const test = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const { createWindowGlass, windowEffect, PREF_KEY } = require('../main/window-glass')

const settle = () => new Promise((done) => setTimeout(done, 150))

function harness({ platform = 'darwin', release = '27.0.0', stored, enabled = true, theme = {} } = {}) {
  const calls = []
  const sent = []
  const store = stored === undefined ? {} : { [PREF_KEY]: stored }
  const nativeTheme = Object.assign(new EventEmitter(), theme)
  const powerMonitor = new EventEmitter()
  const power = { saving: false }
  const win = {
    fullScreen: false,
    isFullScreen: () => win.fullScreen,
    isDestroyed: () => false,
    setVibrancy: (v) => calls.push(['vibrancy', v]),
    setBackgroundMaterial: (v) => calls.push(['material', v]),
    setBackgroundColor: (v) => calls.push(['colour', v]),
  }
  const glass = createWindowGlass({
    platform, release, nativeTheme, powerMonitor, enabled,
    execFile: (file, args, options, done) => (power.answer || ((fn) => fn(null, ` lowpowermode         ${power.saving ? 1 : 0}\n`)))(done),
    prefs: () => ({ get: (key, fallback) => (key in store ? store[key] : fallback), set: (key, value) => { store[key] = value } }),
    solidColour: () => '#EDF2F0',
    getWindow: () => win,
    onChange: (state) => sent.push(state),
  })
  return { glass, win, calls, sent, store, nativeTheme, powerMonitor, power }
}

test('macOS has vibrancy, Windows 11 22H2 acrylic, everything else nothing', () => {
  assert.equal(windowEffect('darwin', '27.0.0'), 'vibrancy')
  assert.equal(windowEffect('win32', '10.0.22621'), 'acrylic')
  assert.equal(windowEffect('win32', '10.0.26100'), 'acrylic')
  assert.equal(windowEffect('win32', '10.0.22000'), '')
  assert.equal(windowEffect('win32', '10.0.19045'), '')
  assert.equal(windowEffect('linux', '6.8.0'), '')
})

test('never set: created with the effect, which goes away before the first frame', () => {
  const { glass, calls } = harness()
  assert.deepEqual(glass.windowOptions(), { backgroundColor: '#00000000', vibrancy: 'popover' }, 'added later it would not be cleared between frames')
  glass.created()
  assert.deepEqual(calls, [['vibrancy', null], ['colour', '#EDF2F0']])
  assert.deepEqual(glass.state(), { window: false, blocked: '' })
})

test('the remembered setting makes the next window glass from its first frame', () => {
  assert.deepEqual(harness({ stored: 'frosted' }).glass.windowOptions(), { backgroundColor: '#00000000', vibrancy: 'popover' })
  assert.deepEqual(harness({ stored: 'clear', platform: 'win32', release: '10.0.26100' }).glass.windowOptions(), { backgroundColor: '#00000000', backgroundMaterial: 'acrylic' })
  assert.deepEqual(harness({ stored: 'clear', platform: 'win32', release: '10.0.19045' }).glass.windowOptions(), { backgroundColor: '#EDF2F0' })
  const { glass, calls } = harness({ stored: 'clear' })
  glass.windowOptions()
  glass.created()
  assert.deepEqual(calls, [], 'nothing to take away')
  assert.equal(harness({ stored: 'nonsense' }).glass.state().window, false)
})

test('on and off while the window is open', async () => {
  const { glass, calls, store } = harness()
  glass.windowOptions()
  glass.created()
  calls.length = 0
  assert.deepEqual(glass.set('frosted'), { window: true, blocked: '' })
  assert.deepEqual(calls, [['vibrancy', 'popover'], ['colour', '#00000000']])
  assert.equal(store[PREF_KEY], 'frosted')
  glass.set('clear')
  assert.deepEqual(calls.splice(2), [['vibrancy', 'fullscreen-ui'], ['colour', '#00000000']])
  assert.deepEqual(glass.set('off'), { window: false, blocked: '' })
  assert.equal(calls.length, 2, 'the page turns solid first')
  await settle()
  assert.deepEqual(calls.slice(2), [['vibrancy', null], ['colour', '#EDF2F0']])
})

test('Windows switches the material', async () => {
  const { glass, calls } = harness({ platform: 'win32', release: '10.0.26100' })
  glass.windowOptions()
  glass.created()
  calls.length = 0
  glass.set('clear')
  glass.set('off')
  await settle()
  assert.deepEqual(calls.filter(([what]) => what === 'material'), [['material', 'acrylic'], ['material', 'none']])
})

test('without a system effect the window stays solid, and menus may still blur', () => {
  const { glass, calls } = harness({ platform: 'linux', release: '6.8.0' })
  glass.windowOptions()
  assert.deepEqual(glass.set('frosted'), { window: false, blocked: '' })
  assert.deepEqual(calls, [])
})

for (const [name, theme, blocked] of [
  ['reduced transparency', { prefersReducedTransparency: true }, 'transparency'],
  ['more contrast', { shouldUseHighContrastColors: true }, 'contrast'],
  ['forced colours', { inForcedColorsMode: true }, 'contrast'],
]) {
  test(`${name}: solid, and the reason is reported`, () => {
    const { glass, calls } = harness({ stored: 'frosted', theme })
    glass.windowOptions()
    glass.created()
    assert.deepEqual(calls, [['vibrancy', null], ['colour', '#EDF2F0']])
    assert.deepEqual(glass.state(), { window: false, blocked })
  })
}

test('the system setting changes while the app runs', async () => {
  const { glass, calls, sent, nativeTheme } = harness({ stored: 'frosted' })
  glass.windowOptions()
  glass.watch()
  nativeTheme.emit('updated')
  assert.equal(sent.length, 0, 'light and dark alone are not our business')
  nativeTheme.prefersReducedTransparency = true
  nativeTheme.emit('updated')
  assert.deepEqual(sent.at(-1), { window: false, blocked: 'transparency' })
  await settle()
  assert.deepEqual(calls, [['vibrancy', null], ['colour', '#EDF2F0']])
  nativeTheme.prefersReducedTransparency = false
  nativeTheme.emit('updated')
  assert.deepEqual(sent.at(-1), { window: true, blocked: '' })
  assert.deepEqual(calls.at(-2), ['vibrancy', 'popover'])
})

test('Low Power Mode of macOS: solid until it ends', () => {
  const { glass, sent, power, powerMonitor } = harness({ stored: 'clear' })
  glass.windowOptions()
  glass.watch()
  assert.equal(sent.length, 0)
  power.saving = true
  powerMonitor.emit('on-battery')
  assert.deepEqual(sent.at(-1), { window: false, blocked: 'power' })
  power.saving = false
  glass.readPower()
  assert.deepEqual(sent.at(-1), { window: true, blocked: '' })
})

test('full screen: solid, and glass again afterwards', async () => {
  const { glass, win, calls, sent } = harness({ stored: 'frosted' })
  glass.windowOptions()
  glass.created()
  win.fullScreen = true
  glass.changed()
  assert.deepEqual(sent.at(-1), { window: false, blocked: '' }, 'menus keep their glass')
  await settle()
  assert.deepEqual(calls, [['vibrancy', null], ['colour', '#EDF2F0']])
  win.fullScreen = false
  glass.changed()
  assert.deepEqual(calls.slice(2), [['vibrancy', 'popover'], ['colour', '#00000000']])
})

test('Low Power Mode: a failed or a late answer does not bring the glass back', () => {
  const { glass, power } = harness({ stored: 'frosted' })
  glass.windowOptions()
  power.saving = true
  glass.readPower()
  assert.equal(glass.state().blocked, 'power')
  power.answer = (done) => done(new Error('timed out'))
  glass.readPower()
  assert.equal(glass.state().blocked, 'power')
  const waiting = []
  power.answer = (done) => waiting.push(done)
  glass.readPower()
  glass.readPower()
  waiting[1](null, ' lowpowermode 1\n')
  waiting[0](null, ' lowpowermode 0\n')
  assert.equal(glass.state().blocked, 'power')
})

test('a brand without glass never gets it', () => {
  const { glass } = harness({ stored: 'frosted', enabled: false })
  assert.deepEqual(glass.windowOptions(), { backgroundColor: '#EDF2F0' })
  assert.deepEqual(glass.set('clear'), { window: false, blocked: '' })
})
