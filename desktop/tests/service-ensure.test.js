// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2226: the four Python services start on first use, through the renderer IPC or the backend's loopback call.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const { createServiceEnsurer, startEnsureServer, BACKOFF_MS } = require('../main/services/service-ensure')

function fakeManager(overrides = {}) {
  const launch = { process: {} }
  const mgr = {
    closing: false, ports: { 'pptx-service': 1 }, starts: 0, running: false, busy: false, restartChecks: 0,
    async start() { mgr.starts++; const reused = mgr.running; mgr.running = true; return { ok: true, reused, launch } },
    async restartIfPackChanged() { mgr.restartChecks++; return { restarted: false } },
    getLaunch: () => (mgr.running ? launch : undefined),
    isRunning: () => mgr.running,
    isBusy: () => mgr.busy,
    ...overrides,
  }
  return mgr
}

function setup(mgr, opts = {}) {
  const clock = { t: 0 }
  const failures = []
  const used = []
  const ensure = createServiceEnsurer({ services: () => mgr, now: () => clock.t, health: async () => true,
    onFailure: (name, e) => { failures.push(`${name}: ${e.message}`); return 'readable sentence' },
    onUse: (name) => used.push(name), ...opts })
  return { ensure, clock, failures, used }
}

test('no Python service is started at launch; each can say whether it is in use', () => {
  for (const create of [
    require('../main/services/pptx-service').createPptxDescriptor,
    require('../main/services/mineru-service').createMineruDescriptor,
    require('../main/services/kokoro-service').createKokoroDescriptor,
    require('../main/services/asr-service').createAsrDescriptor,
  ]) {
    const d = create({ isInstalled: () => true })
    assert.strictEqual(d.eager, false, d.name)
    assert.strictEqual(typeof d.inUse, 'function', d.name)
  }
})

test('first use starts the service; later automatic calls neither start nor probe it again', async () => {
  const mgr = fakeManager()
  let probes = 0
  const { ensure, used } = setup(mgr, { health: async () => { probes++; return true } })
  const first = await ensure('pptx-service')
  assert.deepStrictEqual([first.ok, first.launch], [true, undefined])
  assert.strictEqual((await ensure('pptx-service')).ok, true)
  assert.deepStrictEqual([mgr.starts, probes], [1, 1])
  assert.ok(used.length >= 2)
  mgr.busy = true // an idle stop is running: the call must queue behind it through start()
  await ensure('pptx-service')
  assert.strictEqual(mgr.starts, 2)
})

test('failed starts are retried with growing pauses; a click is never held back; success clears the count', async () => {
  let fail = true
  const mgr = fakeManager()
  mgr.start = async () => { mgr.starts++; if (fail) throw new Error('boom'); mgr.running = true; return { ok: true } }
  const { ensure, clock, failures } = setup(mgr)
  for (const [i, wait] of [...BACKOFF_MS, BACKOFF_MS.at(-1)].entries()) {
    const r = await ensure('pptx-service')
    assert.deepStrictEqual(r, { ok: false, message: 'readable sentence' })
    assert.strictEqual(mgr.starts, i + 1)
    clock.t += wait - 1
    assert.strictEqual((await ensure('pptx-service')).message, 'readable sentence')
    assert.strictEqual(mgr.starts, i + 1, 'held back until the pause is over')
    clock.t += 1
  }
  await ensure('pptx-service')
  const before = mgr.starts
  await ensure('pptx-service', { manual: true })
  assert.strictEqual(mgr.starts, before + 1, 'a click tries at once')
  assert.strictEqual(failures.length, mgr.starts, 'one log record per real attempt')
  fail = false
  assert.strictEqual((await ensure('pptx-service', { manual: true })).ok, true)
  mgr.running = false; fail = true
  await ensure('pptx-service')
  clock.t += BACKOFF_MS[0]
  const n = mgr.starts
  await ensure('pptx-service')
  assert.strictEqual(mgr.starts, n + 1, 'the first pause applies again after a success')
})

test('a click reported by the backend ends the pause at once; without one the pause holds (dev-board#2226)', async () => {
  const mgr = fakeManager()
  mgr.start = async () => { mgr.starts++; throw new Error('boom') }
  const { ensure, clock } = setup(mgr)
  for (const wait of BACKOFF_MS) { await ensure('asr-service'); clock.t += wait }
  await ensure('asr-service') // 300 s pause from here
  clock.t += 1000
  const n = mgr.starts
  await ensure('asr-service')
  assert.strictEqual(mgr.starts, n)
  ensure.clicked('kokoro-service')
  await ensure('asr-service')
  assert.strictEqual(mgr.starts, n, 'a click for another service changes nothing')
  ensure.clicked('asr-service')
  await ensure('asr-service')
  assert.strictEqual(mgr.starts, n + 1)
  clock.t += BACKOFF_MS.at(-1) - 1
  await ensure('asr-service')
  assert.strictEqual(mgr.starts, n + 1, 'the pause after that failure is the long one again')
})

test('a click during a start that then fails: the next request starts again', async () => {
  const mgr = fakeManager()
  const fail = []
  mgr.start = () => { mgr.starts++; return new Promise((_, reject) => fail.push(() => reject(new Error('boom')))) }
  const { ensure } = setup(mgr)
  const first = ensure('asr-service')
  ensure.clicked('asr-service')
  fail.shift()()
  assert.strictEqual((await first).ok, false)
  const second = ensure('asr-service')
  assert.strictEqual(mgr.starts, 2)
  fail.shift()()
  await second
  await ensure('asr-service')
  assert.strictEqual(mgr.starts, 2, 'the click counted once')
})

test('callers during one start share it and its single failure', async () => {
  const mgr = fakeManager()
  mgr.start = async () => { mgr.starts++; await new Promise((r) => setTimeout(r, 10)); throw new Error('boom') }
  const { ensure, failures } = setup(mgr)
  const all = await Promise.all([ensure('pptx-service'), ensure('pptx-service'), ensure('pptx-service', { manual: true })])
  assert.ok(all.every((r) => r.message === 'readable sentence'))
  assert.deepStrictEqual([mgr.starts, failures.length], [1, 1])
})

test('not installed is not a failure; a service without a healthy answer is; quitting records nothing', async () => {
  const off = fakeManager({ start: async () => ({ ok: false, disabled: true }) })
  const a = setup(off)
  assert.deepStrictEqual(await a.ensure('pptx-service'), { ok: false, disabled: true })
  assert.strictEqual(a.failures.length, 0)

  const b = setup(fakeManager(), { health: async () => false })
  assert.strictEqual((await b.ensure('pptx-service')).ok, false)
  assert.match(b.failures[0], /HTTP startup check/)

  const c = setup(fakeManager({ closing: true, start: async () => { throw new Error('services are stopping') } }))
  assert.strictEqual((await c.ensure('pptx-service')).ok, false)
  assert.strictEqual(c.failures.length, 0)
})

test('only a click checks for an upgraded pack', async () => {
  const mgr = fakeManager({ running: true })
  const { ensure } = setup(mgr)
  await ensure('pptx-service')
  assert.strictEqual(mgr.restartChecks, 0)
  await ensure('pptx-service', { manual: true })
  assert.strictEqual(mgr.restartChecks, 1)
})

test('the loopback endpoint needs the token, the path and a known service', async (t) => {
  const asked = []
  const clicked = []
  const server = await startEnsureServer(Object.assign(async (name) => {
    asked.push(name)
    return name === 'asr-service' ? { ok: false, disabled: true } : { ok: false, message: '该组件无法启动' }
  }, { clicked: (name) => clicked.push(name) }))
  t.after(server.close)
  assert.match(server.url, /^http:\/\/127\.0\.0\.1:\d+\/ensure$/)
  const post = (body, token = server.token, url = server.url) => fetch(url, { method: 'POST', body,
    headers: { 'X-AWD-Service-Ensure-Token': token } })
  const ok = JSON.stringify({ names: ['pptx-service'] })
  assert.strictEqual((await post(ok, 'wrong')).status, 403)
  assert.strictEqual((await post(ok, server.token, server.url + 'x')).status, 404)
  assert.strictEqual((await fetch(server.url, { headers: { 'X-AWD-Service-Ensure-Token': server.token } })).status, 404)
  for (const bad of ['', '{}', '{"names":[]}', '{"names":["backend"]}', '{"names":["toString"]}']) {
    assert.strictEqual((await post(bad)).status, 400, bad)
  }
  await assert.rejects(post('x'.repeat(5000)))
  const clickUrl = server.url.replace(/ensure$/, 'clicked')
  assert.strictEqual((await post(ok, 'wrong', clickUrl)).status, 403)
  assert.strictEqual((await post('{"names":["backend"]}', server.token, clickUrl)).status, 400)
  assert.deepStrictEqual([clicked, asked], [[], []])
  assert.strictEqual((await post(ok, server.token, clickUrl)).status, 200)
  assert.deepStrictEqual([clicked, asked], [['pptx-service'], []], 'a click starts nothing by itself')
  assert.deepStrictEqual(asked, [])
  const res = await post(JSON.stringify({ names: ['pptx-service', 'asr-service', 'pptx-service'] }))
  assert.deepStrictEqual((await res.json()).results, {
    'pptx-service': { ok: false, disabled: false, message: '该组件无法启动' },
    'asr-service': { ok: false, disabled: true, message: '' },
  })
  assert.deepStrictEqual(asked, ['pptx-service', 'asr-service'])
})

test('main.js: the endpoint is up before the backend starts, and the IPC goes through the same function as a click', () => {
  const src = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
  assert.match(src, /ipcMain\.handle\('checkba:service-ensure', \(_evt, payload\) => ensureService\(payload && payload\.name, \{ manual: true \}\)\)/)
  const prepare = src.indexOf('.then(() => prepareOnDemandServices(services))')
  assert.ok(prepare > 0 && prepare < src.indexOf(".then(() => services.start('backend')"))
})

test('a slow computer gets at least a minute for each service to come up', () => {
  for (const file of ['pptx-service', 'mineru-service', 'kokoro-service', 'asr-service']) {
    const d = Object.values(require(`../main/services/${file}`)).filter((f) => typeof f === 'function' && /Descriptor$/.test(f.name)).map((f) => f())[0]
    assert.ok(d.startTimeoutMs({}) >= 60000, `${file}: ${d.startTimeoutMs({})}`)
  }
})

test('the backend gets the endpoint only when the shell runs the services', () => {
  const { spawnEnv } = require('../main/services/backend-service')
  const ctx = { packaged: false, projectRoot: path.join(__dirname, '..', '..'), dataDir: '/nonexistent', ports: { backend: 1 }, appVersion: '0.0.0' }
  assert.strictEqual(spawnEnv(ctx).AWD_SERVICE_ENSURE_URL, undefined)
  const env = spawnEnv({ ...ctx, serviceEnsure: { url: 'http://127.0.0.1:9/ensure', token: 'tok' } })
  assert.deepStrictEqual([env.AWD_SERVICE_ENSURE_URL, env.AWD_SERVICE_ENSURE_TOKEN], ['http://127.0.0.1:9/ensure', 'tok'])
})
