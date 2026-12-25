// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// The glass setting (dev-board#2764): what a new install and an update start with, and when glass is shown.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/utils/glass.js', import.meta.url), 'utf8').replace(/^import.*$/gm, '')
let copy = 0

/** A fresh copy of the module with its own storage, page and shell. */
async function start({ stored = {}, brand = true, shell = { window: true, blocked: '' }, media = [] } = {}) {
  const attributes = new Map()
  const answers = []
  globalThis.uni = {
    getStorageInfoSync: () => ({ keys: Object.keys(stored) }),
    getStorageSync: (key) => stored[key] ?? '', setStorageSync: (key, value) => { stored[key] = value },
    $emit() {},
  }
  globalThis.document = {
    getElementById: () => ({}), documentElement: {
      setAttribute: (k, v) => attributes.set(k, v), removeAttribute: (k) => attributes.delete(k),
      toggleAttribute: (k, on) => { if (on) attributes.set(k, ''); else attributes.delete(k) },
    },
  }
  let push
  globalThis.window = {
    matchMedia: (query) => ({ matches: media.includes(query), addEventListener() {} }),
    checkbaDesktop: shell && { glass: { set: async (mode) => { answers.push(mode); return { ...shell, window: shell.window && mode !== 'off' } }, onState: (fn) => { push = fn } } },
  }
  const glass = await import(`data:text/javascript,${encodeURIComponent(`const GLASS = ${brand}\n${source}\n// ${copy++}`)}`)
  glass.initGlass()
  await new Promise((done) => setTimeout(done))
  return { glass, stored, attributes, answers, push: (state) => push(state) }
}

test('a new install starts with Frosted and gets no hint', async () => {
  const app = await start({ stored: { app_language: 'zh-CN' } })
  assert.equal(app.glass.getGlassMode(), 'frosted')
  assert.equal(app.attributes.get('data-glass'), 'frosted')
  assert.ok(app.attributes.has('data-glass-window'))
  assert.equal(app.glass.takeGlassHint(), false)
})

test('an update stays Off and gets the hint once', async () => {
  const app = await start({ stored: { app_language: 'zh-CN', awd_launch_duration_ms: '900' } })
  assert.equal(app.glass.getGlassMode(), 'off')
  assert.equal(app.attributes.size, 0)
  assert.equal(app.glass.takeGlassHint(), true)
  assert.equal(app.glass.takeGlassHint(), false)
  assert.equal((await start({ stored: app.stored })).glass.takeGlassHint(), false, 'nor after a restart')
})

test('no hint for someone who found the setting first', async () => {
  const app = await start({ stored: { awd_theme: 'dark' } })
  app.glass.setGlassMode('clear')
  assert.equal(app.glass.takeGlassHint(), false)
})

test('the choice stays', async () => {
  const app = await start({ stored: { awd_glass: 'clear', awd_theme: 'dark' } })
  assert.equal(app.glass.getGlassMode(), 'clear')
  assert.deepEqual(app.answers, ['clear'])
})

test('the browser version and older shells start Off and decide nothing yet', async () => {
  const app = await start({ shell: null })
  assert.equal(app.glass.getGlassMode(), 'off')
  assert.equal('awd_glass' in app.stored, false)
})

test('the system asks for solid surfaces: nothing is glass, the setting stays, the hint waits', async () => {
  for (const against of [{ media: ['(prefers-reduced-transparency: reduce)'] }, { media: ['(prefers-contrast: more)'] }, { shell: { window: false, blocked: 'power' } }]) {
    const app = await start({ stored: { awd_glass: 'frosted' }, ...against })
    assert.equal(app.attributes.size, 0)
    assert.equal(app.glass.getGlassMode(), 'frosted')
  }
  const update = await start({ stored: { awd_theme: 'light' }, media: ['(prefers-reduced-transparency: reduce)'] })
  assert.equal(update.glass.takeGlassHint(), false)
  assert.equal(update.stored.awd_glass_hint, 'due')
})

test('quick changes: only the last answer of the shell counts', async () => {
  const app = await start({ stored: { awd_glass: 'off' } })
  const waiting = []
  window.checkbaDesktop.glass.set = (mode) => new Promise((done) => waiting.push(() => done({ window: mode !== 'off', blocked: '' })))
  app.glass.setGlassMode('frosted')
  assert.equal(app.attributes.has('data-glass-window'), false, 'not see-through before the window is')
  app.glass.setGlassMode('off')
  waiting[1]()
  waiting[0]()
  await new Promise((done) => setTimeout(done))
  assert.equal(app.attributes.size, 0)
})

test('full screen: the frame turns solid, menus keep their glass', async () => {
  const app = await start({ stored: { awd_glass: 'frosted' } })
  app.push({ window: false, blocked: '' })
  assert.equal(app.attributes.get('data-glass'), 'frosted')
  assert.equal(app.attributes.has('data-glass-window'), false)
})

test('a brand without glass: always Off', async () => {
  const app = await start({ brand: false })
  assert.equal(app.glass.setGlassMode('frosted'), 'off')
  assert.equal(app.attributes.size, 0)
})
