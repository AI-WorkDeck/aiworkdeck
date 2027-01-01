// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Keep this computer awake for remote access (dev-board#1918).
const test = require('node:test')
const assert = require('node:assert')
const { EventEmitter } = require('node:events')
const { spawn, execFileSync } = require('node:child_process')
const path = require('node:path')
const { createKeepAwake, registerKeepAwakeIpc } = require('../main/keep-awake')
const { MacosSystemSleepAssertion } = require('../main/power/macos-system-sleep-assertion')
const { WindowsPowerRequestAssertion } = require('../main/power/windows-power-request')

const quiet = { warn() {} }
const settle = () => new Promise((resolve) => setImmediate(resolve))

function fakeBlocker() {
  const held = new Map()
  let id = 0
  return { held, start: (type) => { held.set(++id, type); return id }, stop: (n) => held.delete(n), isStarted: (n) => held.has(n) }
}

function setup(t, { works = true, answer = { mode: 'off', hold: false } } = {}) {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const s = { answer, works, asked: 0, held: false, clock: 0, blocker: fakeBlocker(), power: new EventEmitter() }
  const assertion = { start: () => (s.held = s.works), stop: () => { s.held = false } }
  s.service = createKeepAwake({
    ask: async () => { s.asked++; if (s.answer instanceof Error) throw s.answer; return s.answer },
    powerMonitor: s.power, powerSaveBlocker: s.blocker, logger: quiet, now: () => s.clock, assertion
  })
  s.awake = () => s.held || s.blocker.held.size > 0
  s.pass = async (ms) => { s.clock += ms; t.mock.timers.tick(ms); await settle() }
  return s
}

test('off by default: nothing is held, and it asks only once a minute', async (t) => {
  const s = setup(t)
  assert.deepStrictEqual(await s.service.refresh(), { mode: 'off', active: false })
  assert.strictEqual(s.awake(), false)
  const asked = s.asked
  await s.pass(59_000)
  assert.strictEqual(s.asked, asked)
  await s.pass(1_000)
  assert.strictEqual(s.asked, asked + 1)
})

test('follows the backend: on holds, idle or off lets go at once', async (t) => {
  const s = setup(t)
  s.answer = { mode: 'on', hold: true }
  assert.deepStrictEqual(await s.service.refresh(), { mode: 'on', active: true })
  assert.ok(s.held)
  s.answer = { mode: 'auto', hold: false }
  assert.deepStrictEqual(await s.service.refresh(), { mode: 'auto', active: false })
  assert.strictEqual(s.awake(), false)
  s.answer = { mode: 'auto', hold: true }
  await s.pass(10_000)
  assert.ok(s.held, 'an answer that starts is noticed within ten seconds')
  s.answer = { mode: 'off', hold: false }
  await s.service.refresh()
  assert.strictEqual(s.awake(), false)
})

test('a restarting backend does not drop the hold, a dead one does', async (t) => {
  for (const silence of [null, new Error('refused')]) {
    const s = setup(t, { answer: { mode: 'on', hold: true } })
    await s.service.refresh()
    s.answer = silence
    s.clock = 120_000
    await s.service.refresh()
    assert.ok(s.held)
    s.clock = 120_001
    await s.service.refresh()
    assert.strictEqual(s.awake(), false)
    s.service.dispose()
    t.mock.timers.reset()
  }
})

test('when the system hold fails Electron stands in, and it is replaced once the hold works', async (t) => {
  const s = setup(t, { works: false, answer: { mode: 'on', hold: true } })
  assert.strictEqual((await s.service.refresh()).active, true)
  assert.deepStrictEqual([...s.blocker.held.values()], ['prevent-app-suspension'])
  s.works = true
  await s.service.refresh()
  assert.ok(s.held)
  assert.strictEqual(s.blocker.held.size, 0)
})

test('a change made while a question is on its way still wins', async (t) => {
  const answers = []
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const assertion = { held: false, start() { return (this.held = true) }, stop() { this.held = false } }
  const service = createKeepAwake({ ask: () => new Promise((r) => answers.push(r)), powerMonitor: new EventEmitter(),
    powerSaveBlocker: fakeBlocker(), logger: quiet, assertion })
  await settle()
  const changed = service.refresh()
  answers[0]({ mode: 'on', hold: true })
  await settle()
  answers[1]({ mode: 'off', hold: false })
  assert.deepStrictEqual(await changed, { mode: 'off', active: false })
  assert.strictEqual(assertion.held, false)
})

test('waking up asks again; after quitting nothing is held, asked or taken again', async (t) => {
  const s = setup(t, { answer: { mode: 'on', hold: true } })
  await s.service.refresh()
  let asked = s.asked
  s.power.emit('resume')
  await settle()
  assert.strictEqual(s.asked, asked + 1)
  const late = s.service.refresh()
  s.service.dispose()
  assert.strictEqual(s.awake(), false)
  await late
  asked = s.asked
  s.power.emit('resume')
  await s.pass(120_000)
  assert.strictEqual(s.asked, asked)
  assert.strictEqual(s.awake(), false)
})

test('only the main window may ask', async () => {
  let handler
  registerKeepAwakeIpc({ handle: (name, fn) => { assert.strictEqual(name, 'checkba:keep-awake-refresh'); handler = fn } },
    { refresh: () => 'state' }, (event) => event.ok)
  assert.strictEqual(await handler({ ok: false }), null)
  assert.strictEqual(await handler({ ok: true }), 'state')
})

test('Mac: a lost caffeinate is reported and retried later, a stopped one is not', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const children = []
  let clock = 0
  let failures = 0
  const mac = new MacosSystemSleepAssertion({ logger: quiet, now: () => clock, onUnexpectedFailure: () => failures++,
    spawn: (...args) => { const c = Object.assign(new EventEmitter(), { args, kill() { this.killed = true } }); children.push(c); return c } })
  assert.ok(mac.start())
  assert.ok(mac.start())
  assert.strictEqual(children.length, 1)
  assert.deepStrictEqual(children[0].args.slice(0, 2), ['/usr/bin/caffeinate', ['-i', '-s', '-w', String(process.pid)]])
  children[0].emit('error', new Error('x'))
  children[0].emit('exit', 1, null)
  assert.strictEqual(failures, 1)
  assert.strictEqual(mac.start(), false)
  clock = 30_000
  t.mock.timers.tick(30_000)
  assert.strictEqual(failures, 2)
  assert.ok(mac.start())
  mac.stop()
  assert.ok(children[1].killed)
  children[1].emit('exit', null, 'SIGTERM')
  assert.strictEqual(failures, 2)
})

test('Mac: the real hold ends when it is stopped and when the app is killed', { skip: process.platform !== 'darwin' }, async () => {
  const held = (pid) => execFileSync('/usr/bin/pmset', ['-g', 'assertions'], { encoding: 'utf8' }).includes(`pid ${pid}(caffeinate)`)
  const until = async (want, pid) => {
    for (let i = 0; i < 100 && held(pid) !== want; i++) await new Promise((r) => setTimeout(r, 50))
    assert.strictEqual(held(pid), want)
  }
  const app = `const { MacosSystemSleepAssertion: A } = require(${JSON.stringify(path.join(__dirname, '../main/power/macos-system-sleep-assertion'))})
    const a = new A(); a.start(); console.log(a.child.pid); setInterval(() => {}, 1000); process.on('SIGUSR2', () => a.stop())`
  for (const signal of ['SIGUSR2', 'SIGKILL']) {
    const child = spawn(process.execPath, ['-e', app], { stdio: ['ignore', 'pipe', 'inherit'] })
    try {
      const pid = Number(await new Promise((r) => child.stdout.once('data', r)))
      await until(true, pid)
      child.kill(signal)
      await until(false, pid)
    } finally {
      child.kill('SIGKILL')
    }
  }
})

function windows({ standby = false, refuse = () => false, load } = {}) {
  const w = { held: new Set(), asked: [], failures: 0, power: new EventEmitter() }
  const addon = {
    isModernStandbyCapable: () => standby,
    acquirePowerRequest: (reason, types) => { w.asked.push(types); if (refuse(types)) throw new Error('no'); const r = { types }; w.held.add(r); return r },
    releasePowerRequest: (r) => assert.ok(w.held.delete(r))
  }
  w.assertion = new WindowsPowerRequestAssertion({ reason: 'test', powerMonitor: w.power, logger: quiet,
    onUnexpectedFailure: () => w.failures++, loadAddon: load || (() => addon) })
  w.types = () => [...w.held].map((r) => r.types)
  return w
}

test('Windows: asks for the system and the app, and the display only where standby follows it', () => {
  for (const [standby, types] of [[false, 5], [true, 7], [null, 7]]) {
    const w = windows({ standby })
    assert.ok(w.assertion.start())
    assert.ok(w.assertion.start())
    assert.deepStrictEqual(w.types(), [types])
    w.assertion.stop()
    w.assertion.stop()
    assert.deepStrictEqual(w.types(), [])
    w.power.emit('resume')
    assert.deepStrictEqual(w.types(), [], 'nothing comes back after stopping')
  }
})

test('Windows: a refused display still leaves the system held; the request is renewed on resume and on mains power', () => {
  const w = windows({ standby: true, refuse: (types) => types & 2 })
  assert.ok(w.assertion.start())
  assert.deepStrictEqual(w.types(), [5])
  w.power.emit('resume')
  w.power.emit('on-ac')
  assert.deepStrictEqual(w.types(), [5])
  assert.deepStrictEqual(w.asked, [7, 5, 7, 5, 7, 5])
})

test('Windows: a refusal waits before the next try, a missing component names the stand-in', (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  let no = true
  const w = windows({ standby: true, refuse: () => no })
  assert.strictEqual(w.assertion.start(), false)
  assert.strictEqual(w.assertion.start(), false)
  assert.strictEqual(w.asked.length, 2)
  assert.strictEqual(w.assertion.fallbackBlockerType(), 'prevent-display-sleep')
  t.mock.timers.tick(30_000)
  assert.strictEqual(w.failures, 1)
  no = false
  assert.ok(w.assertion.start())
  let loads = 0
  const missing = windows({ load: () => { loads++; throw new Error('missing') } })
  assert.strictEqual(missing.assertion.start(), false)
  assert.strictEqual(missing.assertion.start(), false)
  assert.strictEqual(loads, 1)
  assert.strictEqual(missing.assertion.fallbackBlockerType(), 'prevent-app-suspension')
})
