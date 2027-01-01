// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const path = require('path')
const { createServiceManager, findFreePort, isPortOpen } = require('../main/services/service-manager')
const { watchDatabaseNote, withDatabaseNote, databaseStopped, NOTE } = require('../main/services/database-note')

// 用 node 自身起一个最小 HTTP 服务当"假服务"，验证 spawn/端口等待/停止全链路
const FAKE_SERVICE = `
  const http = require('http');
  const port = Number(process.env.PORT);
  http.createServer((req, res) => res.end('ok')).listen(port, '127.0.0.1');
`

function fakeDescriptor(overrides) {
  return Object.assign({
    name: 'fake',
    eager: true,
    logName: 'fake',
    port: async () => findFreePort(),
    startTimeoutMs: () => 10000,
    commands: (ctx) => [{
      cmd: process.execPath,
      args: ['-e', FAKE_SERVICE],
      env: { ...process.env, PORT: String(ctx.ports.fake) },
      cwd: ctx.dataDir
    }]
  }, overrides)
}

function makeManager(t) {
  const mgr = createServiceManager({
    packaged: false,
    resourcesPath: null,
    dataDir: require('os').tmpdir(),
    projectRoot: path.join(__dirname, '..')
  })
  // 断言失败时也要关闭子服务，否则测试报告失败后仍会挂到 CI 超时。
  t.after(() => mgr.stopAll())
  return mgr
}

test('findFreePort returns a usable port', async () => {
  const port = await findFreePort()
  assert.ok(port > 0)
  assert.strictEqual(await isPortOpen(port), false)
})

test('start/stop lifecycle: spawns, waits for port, stops', async (t) => {
  const mgr = makeManager(t)
  mgr.register(fakeDescriptor())
  await mgr.allocatePorts()
  const res = await mgr.start('fake')
  assert.strictEqual(res.ok, true)
  assert.strictEqual(res.reused, false)
  const response = await fetch(`http://127.0.0.1:${mgr.ports.fake}`, {
    signal: AbortSignal.timeout(3000)
  })
  assert.strictEqual(response.status, 200)
  assert.strictEqual(await response.text(), 'ok')
  await mgr.stop('fake')
  assert.strictEqual(await isPortOpen(mgr.ports.fake), false)
})

test('startup readiness releases the window gate but checkHealth remains full health with the original deadline', async (t) => {
  const mgr = makeManager(t)
  let full = false
  mgr.register(fakeDescriptor({ startupHealth: async () => isPortOpen(mgr.ports.fake), health: async () => full,
    startTimeoutMs: () => 5000 }))
  await mgr.allocatePorts()
  const before = Date.now()
  const result = await mgr.start('fake')
  assert.strictEqual(result.ok, true); assert.strictEqual(result.fullReady, false)
  const launch = mgr.getLaunch('fake')
  assert.ok(launch.deadline >= before + 5000 && launch.deadline <= Date.now() + 5000)
  assert.strictEqual(await mgr.checkHealth('fake'), false)
  assert.strictEqual(mgr.getLaunch('fake').deadline, launch.deadline)
  full = true
  assert.strictEqual(await mgr.checkHealth('fake'), true)
  assert.strictEqual(launch.fullReady, true)
})

test('startup readiness never waits for a full-health probe that is still pending', async (t) => {
  const mgr = makeManager(t)
  let releaseFull, observedStartup, fullCalls = 0, result
  const full = new Promise(resolve => { releaseFull = resolve })
  const observed = new Promise(resolve => { observedStartup = resolve })
  mgr.register(fakeDescriptor({
    startupHealth: async () => {
      const ready = await isPortOpen(mgr.ports.fake)
      if (ready) observedStartup()
      return ready
    },
    health: () => { fullCalls++; return full },
  }))
  await mgr.allocatePorts()
  const starting = mgr.start('fake').then(value => { result = value; return value })
  try {
    await observed
    await new Promise(setImmediate)
    assert.equal(result?.ok, true, 'the startup gate must resolve while full health is unresolved')
    assert.equal(result.fullReady, false)
    assert.equal(fullCalls, 0, 'full health belongs to the supervisor after startup has returned')
  } finally { releaseFull(false); await starting }
})

test('startup metadata is attached to the exact owned launch', async (t) => {
  const mgr = makeManager(t)
  let probedLaunch
  mgr.register(fakeDescriptor({ startupHealth: async (_ctx, port, _build, launch) => {
    if (!(await isPortOpen(port))) return false
    probedLaunch = launch
    if (launch) launch.coreReadPaths = ['/api/projects/:id/files']
    return true
  } }))
  await mgr.allocatePorts()
  const result = await mgr.start('fake')
  assert.strictEqual(probedLaunch, mgr.getLaunch('fake'))
  assert.strictEqual(result.launch, probedLaunch)
  assert.deepEqual(result.launch.coreReadPaths, ['/api/projects/:id/files'])
})

test('an old full-health probe cannot return success after another owned launch replaces it', async (t) => {
  const mgr = makeManager(t)
  let resolveOld
  const oldProcess = {}, newProcess = {}
  const oldLaunch = { process: oldProcess, fullReady: false }
  const newLaunch = { process: newProcess, fullReady: false }
  mgr.procs.set('fake', oldProcess); mgr.launches.set('fake', oldLaunch)
  mgr.healthChecks.set('fake', () => new Promise(resolve => { resolveOld = resolve }))
  const probing = mgr.checkHealth('fake', oldLaunch)
  mgr.procs.set('fake', newProcess); mgr.launches.set('fake', newLaunch)
  mgr.healthChecks.set('fake', async () => false)
  resolveOld(true)
  try {
    assert.equal(await probing, false)
    assert.equal(newLaunch.fullReady, false)
    assert.equal(oldLaunch.fullReady, false)
  } finally { mgr.procs.clear() }
})

test('reuses already-open port without spawning', async (t) => {
  const http = require('http')
  const server = http.createServer((req, res) => res.end('ok'))
  const port = await findFreePort()
  await new Promise((r) => server.listen(port, '127.0.0.1', r))
  try {
    const mgr = makeManager(t)
    mgr.register(fakeDescriptor({ port: async () => port }))
    await mgr.allocatePorts()
    const res = await mgr.start('fake')
    assert.strictEqual(res.reused, true)
  } finally {
    server.close()
  }
})

test('verifyReuse=false triggers reallocatePort instead of reusing foreign process', async (t) => {
  const http = require('http')
  // 陌生进程占着首选端口
  const foreign = http.createServer((req, res) => res.end('not ours'))
  const occupied = await findFreePort()
  await new Promise((r) => foreign.listen(occupied, '127.0.0.1', r))
  try {
    const mgr = makeManager(t)
    mgr.register(fakeDescriptor({
      port: async () => occupied,
      verifyReuse: async () => false,
      reallocatePort: async () => findFreePort()
    }))
    await mgr.allocatePorts()
    const res = await mgr.start('fake')
    assert.strictEqual(res.ok, true)
    assert.strictEqual(res.reused, false)
    assert.notStrictEqual(mgr.ports.fake, occupied)
    await mgr.stopAll()
  } finally {
    foreign.close()
  }
})

test('verifyReuse=true keeps old reuse semantics', async (t) => {
  const http = require('http')
  const server = http.createServer((req, res) => res.end('ok'))
  const port = await findFreePort()
  await new Promise((r) => server.listen(port, '127.0.0.1', r))
  try {
    const mgr = makeManager(t)
    mgr.register(fakeDescriptor({ port: async () => port, verifyReuse: async () => true }))
    await mgr.allocatePorts()
    const res = await mgr.start('fake')
    assert.strictEqual(res.reused, true)
  } finally {
    server.close()
  }
})

test('backend allocator skips foreign listener using isolated ports', async (t) => {
  const http = require('http')
  const { allocateBackendPort } = require('../main/services/backend-service')
  const holder = http.createServer((req, res) => res.end('foreign'))
  await new Promise((resolve) => holder.listen(0, '127.0.0.1', resolve))
  t.after(() => holder.close())
  const occupied = holder.address().port
  const free = await findFreePort()
  const port = await allocateBackendPort({ packaged: true }, [occupied, free])
  assert.strictEqual(port, free)
})

test('spawned backend env.SERVER_PORT always follows ctx.ports.backend, not an inherited SERVER_PORT', () => {
  // 原实现是 `if (!env.SERVER_PORT) env.SERVER_PORT = String(ctx.ports.backend)`——
  // 宿主 shell/环境如果恰好已经设过 SERVER_PORT（不少框架的常见变量名），这个判断
  // 会让继承值赢，JVM 绑到一个 ServiceManager 根本不知道的端口上；waitStartOrExit
  // 还在死等 ctx.ports.backend 那个端口开放，永远等不到，把明明健康的 JVM 当启动
  // 失败杀掉重试。ctx.ports.backend 是 allocateBackendPort() 已经选定、渲染层也据此
  // 注入 apiBaseUrl 的唯一真源，必须无条件赢过任何继承值。
  const { createBackendDescriptor } = require('../main/services/backend-service')
  const d = createBackendDescriptor()
  const prevServerPort = process.env.SERVER_PORT
  process.env.SERVER_PORT = '6001' // 模拟宿主环境已经设过这个变量，且与分配到的端口不同
  try {
    const ctx = {
      packaged: false,
      resourcesPath: null,
      dataDir: require('os').tmpdir(),
      projectRoot: path.join(__dirname, '..'),
      ports: { backend: 5269 }
    }
    const cmds = d.commands(ctx)
    assert.strictEqual(cmds[0].env.SERVER_PORT, '5269')
  } finally {
    if (prevServerPort === undefined) delete process.env.SERVER_PORT
    else process.env.SERVER_PORT = prevServerPort
  }
})

test('falls through failed candidate to next command', async (t) => {
  const mgr = makeManager(t)
  mgr.register(fakeDescriptor({
    commands: (ctx) => [
      // 第一个候选立刻退出（崩溃路径）
      { cmd: process.execPath, args: ['-e', 'process.exit(1)'], env: process.env, cwd: ctx.dataDir },
      { cmd: process.execPath, args: ['-e', FAKE_SERVICE], env: { ...process.env, PORT: String(ctx.ports.fake) }, cwd: ctx.dataDir }
    ]
  }))
  await mgr.allocatePorts()
  const res = await mgr.start('fake')
  assert.strictEqual(res.ok, true)
  await mgr.stopAll()
})

test('dev-board#2266: a running service restarts once its pack directory changed, and only then', async (t) => {
  const mgr = makeManager(t)
  let root = '/packs/pptx-runtime/1.0.8'
  mgr.register(fakeDescriptor({ packRoot: () => root }))
  await mgr.allocatePorts()
  assert.strictEqual((await mgr.start('fake')).ok, true)
  const first = mgr.procs.get('fake')
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: false }, 'same pack: keep running')
  assert.strictEqual(mgr.procs.get('fake'), first)

  root = '/packs/pptx-runtime/1.0.9'
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: true })
  const second = mgr.procs.get('fake')
  assert.ok(second && second !== first, 'a new process runs the upgraded pack')
  assert.strictEqual(mgr.getLaunch('fake').packRoot, root)
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: false }, 'no restart loop')

  await mgr.stop('fake')
  root = '/packs/pptx-runtime/1.1.0'
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: false }, 'a stopped service is not started')
})

test('dev-board#2266: services without a pack are never restarted by the pack check', async (t) => {
  const mgr = makeManager(t)
  mgr.register(fakeDescriptor())
  await mgr.allocatePorts()
  await mgr.start('fake')
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: false })
  assert.deepStrictEqual(await mgr.restartIfPackChanged('missing'), { restarted: false })
})

test('dev-board#2266 review: a pack restart waits while the service is in use, and when that cannot be checked', async (t) => {
  const mgr = makeManager(t)
  let root = '/packs/pptx-runtime/1.0.8'
  let busy = true
  mgr.register(fakeDescriptor({ packRoot: () => root, inUse: async () => { if (busy === 'throw') throw new Error('backend down'); return busy } }))
  await mgr.allocatePorts()
  await mgr.start('fake')
  const first = mgr.procs.get('fake')
  root = '/packs/pptx-runtime/1.0.9'
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: false, deferred: true }, 'a deck is being made')
  assert.strictEqual(mgr.procs.get('fake'), first)
  busy = 'throw'
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: false, deferred: true }, 'unknown = wait')
  busy = false
  assert.deepStrictEqual(await mgr.restartIfPackChanged('fake'), { restarted: true }, 'idle: restart onto the new pack')
  assert.notStrictEqual(mgr.procs.get('fake'), first)
})

test('dev-board#2266 review: the pptx descriptor asks the backend in-use endpoint', async (t) => {
  const http = require('http')
  const { backendSaysInUse } = require('../main/services/pptx-service')
  let answer = { code: 0, inUse: true }
  const srv = http.createServer((req, res) => {
    assert.strictEqual(req.url, '/api/packs/pptx-runtime/in-use')
    // Since dev-board#2446 the backend refuses callers without the per-launch credential, like the real filter.
    const token = require('../main/services/backend-access-token')
    if (req.headers[token.TOKEN_HEADER.toLowerCase()] !== token.LAUNCH_TOKEN) {
      res.writeHead(403, { 'content-type': 'application/json' }); return res.end(JSON.stringify({ code: 403, message: 'LOCAL_CREDENTIAL_REQUIRED' }))
    }
    if (answer === 500) { res.writeHead(500); return res.end('x') }
    res.setHeader('content-type', 'application/json'); res.end(JSON.stringify(answer))
  })
  await new Promise((r) => srv.listen(0, '127.0.0.1', r))
  t.after(() => srv.close())
  const ctx = { ports: { backend: srv.address().port } }
  assert.strictEqual(await backendSaysInUse(ctx, 'pptx-runtime'), true)
  answer = { code: 0, inUse: false }
  assert.strictEqual(await backendSaysInUse(ctx, 'pptx-runtime'), false)
  answer = 500
  assert.strictEqual(await backendSaysInUse(ctx, 'pptx-runtime'), true, 'an error answer counts as busy')
  assert.strictEqual(await backendSaysInUse({ ports: { backend: 1 } }, 'pptx-runtime'), true, 'unreachable counts as busy')
  assert.strictEqual(await backendSaysInUse({ ports: {} }, 'pptx-runtime'), false, 'no backend in this process')
})

// dev-board#3130: a backend that has to copy the database first may need longer than the start limit.
const LATE_SERVICE = (ms) => `setTimeout(() => { ${FAKE_SERVICE} }, ${ms})`
const commandsOf = (...sources) => (ctx) => sources.map((source) => ({ cmd: process.execPath, args: ['-e', source],
  env: { ...process.env, PORT: String(ctx.ports.fake) }, cwd: ctx.dataDir }))

test('the start limit does not run while the service says it is working, and starts again after that', async (t) => {
  const mgr = makeManager(t)
  const until = Date.now() + 2500
  let spawned = 0
  mgr.register(fakeDescriptor({ startTimeoutMs: () => 1200, working: () => Date.now() < until,
    commands: (ctx) => { spawned++; return commandsOf(LATE_SERVICE(3000))(ctx) }, moreCommandsAfterFailure: () => assert.fail('no other Java') }))
  await mgr.allocatePorts()
  const started = mgr.start('fake')
  await new Promise((resolve) => setTimeout(resolve, 1800))
  assert.ok(mgr.getLaunch('fake').deadline > Date.now(), 'requests held for the start see the longer limit too')
  assert.equal((await started).ok, true)
  assert.equal(spawned, 1)
})

test('a service that stopped working and does not answer is still ended at the limit', async (t) => {
  const mgr = makeManager(t)
  const begun = Date.now()
  mgr.register(fakeDescriptor({ startTimeoutMs: () => 600, working: () => Date.now() < begun + 1000, commands: commandsOf('setInterval(() => {}, 1000)') }))
  await mgr.allocatePorts()
  await assert.rejects(mgr.start('fake'), /failed to start/)
  assert.ok(Date.now() - begun >= 1200 && Date.now() - begun < 8000)
  assert.equal(mgr.procs.has('fake'), false, 'nothing left running')
})

test('a service that ended on purpose is not started again with another command; one that crashed is', async (t) => {
  for (const purpose of [true, false]) {
    const mgr = makeManager(t)
    let tried = 0
    mgr.register(fakeDescriptor({ endedOnPurpose: (launch) => purpose && launch.startedAt <= Date.now(), commands: commandsOf('process.exit(1)'),
      moreCommandsAfterFailure: (ctx) => { tried++; return commandsOf(FAKE_SERVICE)(ctx).map((c) => ({ ...c, cmd: 'node' })) } }))
    await mgr.allocatePorts()
    if (purpose) await assert.rejects(mgr.start('fake'), /failed to start/)
    else assert.equal((await mgr.start('fake')).ok, true)
    assert.equal(tried, purpose ? 0 : 1)
  }
})

// dev-board#3130: with no space left on the disk neither the log nor the note can be written.
test('a full disk: the output is still read, and says why the backend stopped and how much space is missing', async (t) => {
  const fs = require('fs')
  const dataDir = fs.mkdtempSync(path.join(require('os').tmpdir(), 'full-disk-'))
  t.after(() => fs.rmSync(dataDir, { recursive: true, force: true }))
  fs.mkdirSync(path.join(dataDir, 'logs', 'fake.log'), { recursive: true }) // opening the log fails
  fs.writeFileSync(path.join(dataDir, NOTE), '') // there was no room for what should be in it
  const mgr = createServiceManager({ packaged: true, resourcesPath: null, dataDir, projectRoot: dataDir })
  t.after(() => mgr.stopAll())
  const note = { at: 'x', file: '/data/local.mv.db', backupDir: '/data/database-backups', latestBackup: null, stopped: 'space', missingBytes: 3e8 }
  const stops = `process.stdout.write('x'.repeat(300000) + '\\nAWD_DATABASE_NOTE ' + ${JSON.stringify(JSON.stringify(note))} + '\\n', () => process.exit(1))`
  let source = stops, tried = 0
  mgr.register(fakeDescriptor({ started: watchDatabaseNote, commands: (ctx) => commandsOf(source)(ctx), startTimeoutMs: () => 5000,
    endedOnPurpose: (launch) => databaseStopped({ dir: dataDir, since: launch.startedAt }),
    moreCommandsAfterFailure: () => { tried++; return [] } }))
  await mgr.allocatePorts()
  const failed = { state: 'failed', ok: false }
  await assert.rejects(mgr.start('fake'), /failed to start/)
  assert.equal(tried, 0)
  assert.deepEqual(withDatabaseNote(failed, { dir: dataDir }).database,
    { file: '/data/local.mv.db', backupDir: '', stopped: 'space', missingBytes: 3e8 })
  source = 'process.exit(1)'
  await assert.rejects(mgr.start('fake'), /failed to start/)
  assert.equal(tried, 1)
  assert.equal(withDatabaseNote(failed, { dir: dataDir }), failed, 'that was the start before')
})
