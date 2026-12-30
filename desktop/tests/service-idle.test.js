// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2226: an unused Python service is stopped after 10 minutes; one with work running never is.
// Real ServiceManager and real child processes; only the clock and the backend's answer are fake.
const test = require('node:test')
const assert = require('node:assert')
const os = require('node:os')
const { createServiceManager, findFreePort, isPortOpen } = require('../main/services/service-manager')
const { createServiceEnsurer } = require('../main/services/service-ensure')
const { createIdleStopper, idleMinutes } = require('../main/services/service-idle')

const MIN = 60_000
const NAME = 'kokoro-service'
const FAKE = "require('http').createServer((q, s) => s.end('ok')).listen(Number(process.env.PORT), '127.0.0.1')"

async function setup(t, inUse) {
  const mgr = createServiceManager({ packaged: false, dataDir: os.tmpdir(), projectRoot: __dirname })
  t.after(() => mgr.stopAll())
  mgr.register({ name: NAME, eager: false, logName: NAME, inUse, port: findFreePort, startTimeoutMs: () => 10_000,
    commands: (ctx) => [{ cmd: process.execPath, args: ['-e', FAKE], env: { ...process.env, PORT: String(ctx.ports[NAME]) }, cwd: os.tmpdir() }] })
  await mgr.allocatePorts()
  const clock = { t: 1_000_000 }
  const idle = createIdleStopper({ services: mgr, idleMs: 10 * MIN, now: () => clock.t, log: { log() {}, error() {} } })
  const ensure = createServiceEnsurer({ services: () => mgr, health: async () => true, now: () => clock.t,
    onFailure: (_n, e) => e.message, onUse: (n) => idle.touch(n) })
  return { mgr, clock, idle, ensure }
}

test('stops after 10 quiet minutes, frees the port, and the next use starts it again', async (t) => {
  const { mgr, clock, idle, ensure } = await setup(t, async () => false)
  assert.strictEqual((await ensure(NAME)).ok, true)
  const port = mgr.ports[NAME]
  clock.t += 9 * MIN; await idle.tick()
  assert.ok(mgr.isRunning(NAME), 'not yet')
  await ensure(NAME) // used again: the clock restarts
  clock.t += 9 * MIN; await idle.tick()
  assert.ok(mgr.isRunning(NAME))
  clock.t += MIN; await idle.tick()
  assert.strictEqual(mgr.isRunning(NAME), false)
  assert.strictEqual(await isPortOpen(port), false)
  assert.strictEqual((await ensure(NAME)).ok, true)
  assert.strictEqual(await isPortOpen(port), true, 'same port: the backend keeps its address')
})

test('work in progress keeps it running for as long as it takes, then the full quiet period applies', async (t) => {
  let busy = true
  const { mgr, clock, idle, ensure } = await setup(t, async () => busy)
  await ensure(NAME)
  const pid = mgr.getLaunch(NAME).process.pid
  for (let i = 0; i < 24; i++) { clock.t += 10 * MIN; await idle.tick() }
  assert.strictEqual(mgr.getLaunch(NAME).process.pid, pid)
  assert.ok(mgr.isRunning(NAME))
  busy = false
  clock.t += 9 * MIN; await idle.tick()
  assert.ok(mgr.isRunning(NAME), 'counted from the last time it was seen working')
  clock.t += MIN; await idle.tick()
  assert.strictEqual(mgr.isRunning(NAME), false)
})

test('no answer about work in progress counts as busy', async (t) => {
  const { mgr, clock, idle, ensure } = await setup(t, async () => { throw new Error('unreachable') })
  await ensure(NAME)
  clock.t += 60 * MIN; await idle.tick()
  assert.ok(mgr.isRunning(NAME))
})

test('a use that arrives while the stop is being decided wins', async (t) => {
  let answer
  const { mgr, clock, idle, ensure } = await setup(t, () => new Promise((r) => { answer = r }))
  await ensure(NAME)
  const pid = mgr.getLaunch(NAME).process.pid
  clock.t += 10 * MIN
  const tick = idle.tick()
  while (!answer) await new Promise((r) => setTimeout(r, 1))
  const used = ensure(NAME)
  answer(false)
  await tick
  assert.strictEqual((await used).ok, true)
  assert.ok(mgr.isRunning(NAME))
  assert.strictEqual(mgr.getLaunch(NAME).process.pid, pid, 'not even restarted')
})

test('a use that arrives during the stop itself gets a running service back', async (t) => {
  const { mgr, clock, idle, ensure } = await setup(t, async () => false)
  await ensure(NAME)
  clock.t += 10 * MIN
  const stop = mgr._stop.bind(mgr)
  let used
  mgr._stop = (n, o) => { used = used || ensure(NAME); return stop(n, o) }
  await idle.tick()
  assert.strictEqual((await used).ok, true)
  assert.ok(mgr.isRunning(NAME))
  assert.ok(await isPortOpen(mgr.ports[NAME]))
})

test('a service started another way gets its own full quiet period', async (t) => {
  const { mgr, clock, idle } = await setup(t, async () => false)
  await mgr.start(NAME)
  clock.t += 60 * MIN; await idle.tick()
  assert.ok(mgr.isRunning(NAME), 'first seen now')
  clock.t += 10 * MIN; await idle.tick()
  assert.strictEqual(mgr.isRunning(NAME), false)
})

test('AWD_SERVICE_IDLE_MINUTES', () => {
  assert.strictEqual(idleMinutes({}), 10)
  assert.strictEqual(idleMinutes({ AWD_SERVICE_IDLE_MINUTES: '3' }), 3)
  assert.strictEqual(idleMinutes({ AWD_SERVICE_IDLE_MINUTES: '0' }), 0)
  for (const bad of ['x', '-1', ' ']) assert.strictEqual(idleMinutes({ AWD_SERVICE_IDLE_MINUTES: bad }), 10)
})

// Found on an 8 GB Windows machine: every scan followed by an idle stop left one more MinerU worker in memory.
test('Windows: stopping MinerU also ends the worker process it started', { skip: process.platform !== 'win32' }, async (t) => {
  const { createMineruDescriptor } = require('../main/services/mineru-service')
  const { stopTree, stopTimeoutMs } = createMineruDescriptor({ isInstalled: () => true })
  const mgr = createServiceManager({ packaged: false, dataDir: os.tmpdir(), projectRoot: __dirname })
  t.after(() => mgr.stopAll())
  // detached: like a Python worker, it is not ended together with its parent
  const parent = `const w = require('child_process').spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'], { detached: true, stdio: 'ignore' })
    require('http').createServer((q, s) => s.end(String(w.pid))).listen(Number(process.env.PORT), '127.0.0.1')`
  mgr.register({ name: 'mineru-service', eager: false, logName: 'mineru-service', stopTree, stopTimeoutMs, port: findFreePort, startTimeoutMs: () => 10_000,
    commands: (ctx) => [{ cmd: process.execPath, args: ['-e', parent], env: { ...process.env, PORT: String(ctx.ports['mineru-service']) }, cwd: os.tmpdir() }] })
  await mgr.allocatePorts()
  assert.strictEqual((await mgr.start('mineru-service')).ok, true)
  const worker = Number(await (await fetch(`http://127.0.0.1:${mgr.ports['mineru-service']}`)).text())
  const alive = () => { try { process.kill(worker, 0); return true } catch (_) { return false } }
  t.after(() => { if (alive()) process.kill(worker) })
  assert.ok(alive())
  await mgr.stop('mineru-service')
  assert.strictEqual(alive(), false)
})
