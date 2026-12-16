// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const { PassThrough } = require('node:stream')
const { randomUUID } = require('node:crypto')
const path = require('node:path')
const { pathToFileURL } = require('node:url')
const { watchBackendBind, isLaunchBound } = require('../main/services/backend-bind-readiness')
const access = require('../main/services/backend-access-token')

function fixture() {
  const process = Object.assign(new EventEmitter(), { stdout: new PassThrough(), pid: 17, killed: false, exitCode: null, signalCode: null })
  const launch = { process, generation: randomUUID() }
  const line = (generation = launch.generation, pid = 17, port = 5269) => `AWD_BACKEND_BOUND ${generation} ${pid} ${port}\n`
  return { launch, process, line }
}

test('private readiness parser accepts only complete, current-child/generation/port notifications', () => {
  const { launch, process, line } = fixture()
  let current = true
  const clear = watchBackendBind(launch, 5269, () => current)
  for (const invalid of [line(randomUUID()), line(undefined, 18), line(undefined, 17, 5270), 'prefix ' + line(), 'x'.repeat(513) + line(), 'AWD_BACKEND_BOUND malformed\n']) {
    process.stdout.write(invalid); assert.equal(isLaunchBound(launch), false)
  }
  current = false; process.stdout.write(line()); assert.equal(isLaunchBound(launch), false)
  current = true
  const valid = line(); process.stdout.write(valid.slice(0, 20)); assert.equal(isLaunchBound(launch), false)
  process.stdout.write(valid.slice(20)); assert.equal(isLaunchBound(launch), true)
  clear(); process.stdout.write(line()); assert.equal(isLaunchBound(launch), false, 'queued notification cannot undo explicit disposal')
})

test('exit, close and error clear readiness before subsequent lifecycle handlers', () => {
  for (const event of ['exit', 'close', 'error']) {
    const { launch, process, line } = fixture()
    watchBackendBind(launch, 5269, () => true)
    process.stdout.write(line()); assert.equal(isLaunchBound(launch), true)
    process.once(event, () => assert.equal(isLaunchBound(launch), false))
    process.emit(event)
    process.stdout.write(line()); assert.equal(isLaunchBound(launch), false)
  }
})

test('renderer admission follows readiness and fails closed when its provider is missing', () => {
  let listener, bound = false
  const appRoot = path.join(__dirname, 'fixtures', 'synthetic app')
  const session = { webRequest: { onHeadersReceived() {}, onBeforeSendHeaders(fn) { listener = fn } } }
  const options = { getPort: () => 5269, getMainWebContents: () => ({ id: 1 }), getAppContext: () => ({ appRoot }) }
  access.installBackendTokenInjection(session, options)
  const request = { url: 'http://127.0.0.1:5269/api/projects', method: 'GET', webContentsId: 1, frame: { url: pathToFileURL(path.join(appRoot, 'index.html')).href }, requestHeaders: {} }
  function admitted() { let result; listener(request, value => { result = value }); return Boolean(result.requestHeaders[access.TOKEN_HEADER]) }
  assert.equal(admitted(), false)
  access.installBackendTokenInjection(session, { ...options, isBackendReady: () => bound })
  assert.equal(admitted(), false)
  bound = true; assert.equal(admitted(), true)
  bound = false; assert.equal(admitted(), false)
})

test('manager gates probes until its owned child reports bind and uses a new generation after restart', async t => {
  const { ServiceManager, findFreePort } = require('../main/services/service-manager')
  const manager = new ServiceManager({ ports: {} })
  t.after(() => manager.stopAll())
  let calls = 0
  manager.register({ name: 'fixture', requiresBindReady: true, port: findFreePort, startTimeoutMs: () => 4000,
    commands: ctx => [{ cmd: process.execPath, env: { ...process.env, PORT: String(ctx.ports.fixture) }, args: ['-e', `
      const s = require('node:net').createServer(socket => socket.end()).listen(Number(process.env.PORT), '127.0.0.1', () => {
        setTimeout(() => console.log('AWD_BACKEND_BOUND ' + process.env.AWD_BACKEND_LAUNCH_ID + ' ' + process.pid + ' ' + s.address().port), 400);
      });
    `] }],
    startupHealth: () => { calls++; assert.equal(manager.isBound('fixture'), true); return true },
    health: () => { calls++; assert.equal(manager.isBound('fixture'), true); return true }
  })
  await manager.allocatePorts()
  const starting = manager.start('fixture')
  await new Promise(resolve => setTimeout(resolve, 150))
  assert.equal(calls, 0); assert.equal(manager.isBound('fixture'), false)
  assert.equal((await starting).ok, true)
  const first = manager.getLaunch('fixture')
  assert.equal(await manager.checkHealth('fixture'), true)
  const stopping = manager.stop('fixture')
  await new Promise(setImmediate)
  assert.equal(manager.isBound('fixture'), false)
  await stopping
  assert.equal((await manager.start('fixture')).ok, true)
  assert.notEqual(manager.getLaunch('fixture').generation, first.generation)
  assert.equal(isLaunchBound(first), false)
})
