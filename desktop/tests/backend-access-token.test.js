// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const http = require('node:http')
const path = require('node:path')
const { pathToFileURL } = require('node:url')
const { spawnSync } = require('node:child_process')
const token = require('../main/services/backend-access-token')
const backend = require('../main/services/backend-service')

const appRoot = path.join(__dirname, 'fixtures', 'trusted app')
const appUrl = root => pathToFileURL(path.join(root, 'index.html')).href
const own = { url: 'http://127.0.0.1:15269/api/projects/my', port: 15269, method: 'GET',
  webContentsId: 1, mainWebContentsId: 1, frameUrls: [appUrl(appRoot)], appRoot }

test('per-launch 256-bit secret is stable for restarts and independent across shells', () => {
  assert.match(token.LAUNCH_TOKEN, /^[0-9a-f]{64}$/)
  const child = spawnSync(process.execPath, ['-e', `process.stdout.write(require(${JSON.stringify(require.resolve('../main/services/backend-access-token'))}).LAUNCH_TOKEN)`])
  // Keep the child value only in memory; assertions never print either secret.
  assert.equal(child.status, 0)
  assert.equal(child.stdout.toString() === token.LAUNCH_TOKEN, false)
  const ctx = { packaged: false, projectRoot: '/synthetic', ports: {} }
  assert.equal(backend.spawnEnv(ctx).AWD_BACKEND_ACCESS_TOKEN === token.LAUNCH_TOKEN, true)
  assert.equal(backend.spawnEnv(ctx).AWD_BACKEND_ACCESS_TOKEN === backend.spawnEnv(ctx).AWD_BACKEND_ACCESS_TOKEN, true)
  assert.equal(backend.javaLaunchArgs(ctx, 'java').some(arg => arg.includes(token.LAUNCH_TOKEN)), false)
})

test('only trusted initiators receive the secret; workers, panes and foreign frames do not', () => {
  assert.equal(token.shouldAttachToken(own), true)
  for (const change of [
    { webContentsId: undefined }, { webContentsId: 2 }, { frameUrls: [] },
    { frameUrls: ['https://evil.example/', own.frameUrls[0]] },
    { frameUrls: ['http://127.0.0.1:8181/', own.frameUrls[0]] },
    { frameUrls: [appUrl(path.join(__dirname, 'fixtures', 'other app'))] }, { url: 'https://evil.example/' },
    { url: 'http://evil.example:15269/api/projects/my' }, { port: 15270 }
  ]) assert.equal(token.shouldAttachToken({ ...own, ...change }), false, JSON.stringify(change))
  assert.equal(token.shouldAttachToken({ ...own, frameUrls: ['about:srcdoc', own.frameUrls[0]] }), false)
})

test('sandboxed plugins get only their own assets; API access uses the permission-checked parent bridge', () => {
  const plugin = { ...own, frameUrls: ['http://127.0.0.1:15269/api/plugin-web/test/index.html', own.frameUrls[0]] }
  assert.equal(token.shouldAttachToken(plugin), false)
  assert.equal(token.shouldAttachToken({ ...plugin, url: 'http://127.0.0.1:15269/api/plugin-web/test/app.js' }), true)
  assert.equal(token.shouldAttachToken({ ...plugin, url: 'http://127.0.0.1:15269/api/plugin-web/other/app.js' }), false)
  assert.equal(token.shouldAttachToken({ ...plugin, method: 'POST', url: 'http://127.0.0.1:15269/api/plugin-web/test/app.js' }), false)
})

test('PDF guests are read-only and must belong to the application window', () => {
  const pdf = { ...own, webContentsId: 3, hostWebContentsId: 1,
    webContentsUrl: token.PDF_VIEWER_ORIGIN + '/index.html',
    frameUrls: [token.PDF_VIEWER_ORIGIN + '/index.html'], url: 'http://127.0.0.1:15269/api/files/1/download' }
  assert.equal(token.shouldAttachToken(pdf), true)
  assert.equal(token.shouldAttachToken({ ...pdf, hostWebContentsId: 2 }), false)
  assert.equal(token.shouldAttachToken({ ...pdf, method: 'POST' }), false)
  assert.equal(token.shouldAttachToken({ ...pdf, url: own.url }), false)
})

test('network injection strips spoofed headers and never authorizes an unidentified worker', () => {
  let listener
  token.installBackendTokenInjection({ webRequest: { onHeadersReceived() {}, onBeforeSendHeaders(fn) { listener = fn } } }, {
    isBackendReady: () => true, getPort: () => own.port, getMainWebContents: () => ({ id: 1 }), getAppContext: () => ({ appRoot })
  })
  let result
  listener({ url: own.url, method: 'GET', requestHeaders: { 'x-awd-local-token': 'spoof' } }, value => { result = value })
  assert.deepEqual(result.requestHeaders, {})
  listener({ url: own.url, method: 'GET', webContents: { id: 1, getURL: () => own.frameUrls[0] },
    frame: { url: own.frameUrls[0] }, requestHeaders: {} }, value => { result = value })
  assert.equal(result.requestHeaders[token.TOKEN_HEADER] === token.LAUNCH_TOKEN, true)
})

test('foreign initialized/legacy listeners are skipped without disclosing the launch secret or shutting them down', async () => {
  let requests = 0
  const server = http.createServer((_request, response) => {
    assert.equal(Boolean(_request.headers['x-awd-local-token']), false)
    requests++
    response.end(JSON.stringify({ initialized: true, build: 'other-profile' }))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  try {
    const occupied = server.address().port
    const selected = await backend.allocateBackendPort({ packaged: true }, [occupied])
    assert.notEqual(selected, occupied)
    assert.equal(requests, 0)
    assert.equal(await backend.createBackendDescriptor().verifyReuse({}, occupied), false)
    assert.equal(server.listening, true)
    await backend.probeExternalBackendHealth(occupied)
  } finally { await new Promise(resolve => server.close(resolve)) }
})

test('real child launch and supervisor recovery retain authenticated health and shutdown', async t => {
  const { ServiceManager, findFreePort } = require('../main/services/service-manager')
  const { BackendSupervisor } = require('../main/services/backend-supervisor')
  const { once } = require('node:events')
  const manager = new ServiceManager({ packaged: false, projectRoot: '/synthetic', ports: {} })
  const port = await findFreePort()
  const descriptor = backend.createBackendDescriptor()
  descriptor.port = () => port
  descriptor.prepare = async () => {}
  descriptor.startTimeoutMs = () => 5000
  descriptor.stopTimeoutMs = 2000
  descriptor.moreCommandsAfterFailure = () => []
  // Only the backend implementation is a fixture. Production manager, descriptor,
  // environment transport, probes, graceful shutdown and supervisor are exercised.
  descriptor.commands = ctx => [{ cmd: process.execPath, env: backend.spawnEnv(ctx), args: ['-e', `
    const server = require('node:http').createServer((q,r)=>{
      if(q.headers['x-awd-local-token'] !== process.env.AWD_BACKEND_ACCESS_TOKEN) {r.statusCode=403;r.end();return}
      if(q.url === '/api/desktop/shutdown') {
        if(q.headers['x-awd-backend-control-token'] !== process.env.AWD_BACKEND_CONTROL_TOKEN) {r.statusCode=403;r.end();return}
        r.statusCode=202;r.end();server.close(()=>process.exit(0));return
      }
      r.end(JSON.stringify({status:'UP',phase:'full',initialized:true,build:process.env.AWD_BACKEND_BUILD}));
    }).listen(Number(process.env.SERVER_PORT),'127.0.0.1', () => {
      console.log('AWD_BACKEND_BOUND ' + process.env.AWD_BACKEND_LAUNCH_ID + ' ' + process.pid + ' ' + server.address().port);
    });
  `] }]
  manager.register(descriptor)
  const supervisor = new BackendSupervisor(manager, () => {})
  t.after(async () => { supervisor.stop(); await manager.stopAll() })
  await manager.allocatePorts()
  assert.equal((await manager.start('backend')).ok, true)
  assert.equal(await manager.checkHealth('backend'), true)
  assert.equal((await fetch(`http://127.0.0.1:${port}/api/projects/my`)).status, 403)
  const old = manager.procs.get('backend'); const exited = once(old, 'exit'); old.kill('SIGKILL'); await exited
  assert.equal((await supervisor.recover()).ok, true)
  assert.notEqual(manager.procs.get('backend').pid, old.pid)
  assert.equal(await manager.checkHealth('backend'), true)
  assert.equal((await fetch(`http://127.0.0.1:${port}/api/projects/my`, { headers: { [token.TOKEN_HEADER]: token.LAUNCH_TOKEN } })).status, 200)
  await manager.stop('backend')
})

test('main document CSP blocks worker credentials without changing editor/pane policy or avatar compatibility', () => {
  let receive
  const session = { webRequest: { onBeforeSendHeaders() {}, onHeadersReceived(fn) { receive = fn } } }
  token.installBackendTokenInjection(session, { isBackendReady: () => true, getPort: () => own.port, getMainWebContents: () => ({ id: 1 }), getAppContext: () => ({ appRoot }) })
  let result
  receive({ url: appUrl(appRoot), resourceType: 'mainFrame', webContentsId: 1,
    responseHeaders: { 'content-security-policy': ["script-src 'self'"] } }, value => { result = value })
  assert.deepEqual(result.responseHeaders['content-security-policy'], ["script-src 'self'", "worker-src 'none'"])
  receive({ url: appUrl(appRoot), resourceType: 'mainFrame', webContentsId: 2, responseHeaders: {} }, value => { result = value })
  assert.deepEqual(result.responseHeaders, {})
  receive({ url: 'https://public.example/api/avatar/7', responseHeaders: { 'cross-origin-resource-policy': ['same-site'] } }, value => { result = value })
  assert.deepEqual(result.responseHeaders, { 'Cross-Origin-Resource-Policy': ['cross-origin'] })
})


test('window replacement updates the trusted app root without replacing session listeners', () => {
  let send, receive, registrations = 0
  const session = { webRequest: { onBeforeSendHeaders(fn) { send = fn; registrations++ }, onHeadersReceived(fn) { receive = fn; registrations++ } } }
  const options = root => ({ isBackendReady: () => true, getPort: () => own.port, getMainWebContents: () => ({ id: 1 }), getAppContext: () => ({ appRoot: root }) })
  const oldRoot = path.join(__dirname, 'fixtures', 'old app')
  const newRoot = path.join(__dirname, 'fixtures', 'new app')
  token.installBackendTokenInjection(session, options(oldRoot))
  token.installBackendTokenInjection(session, options(newRoot))
  assert.equal(registrations, 2)
  let result
  for (const root of [oldRoot, newRoot]) {
    send({ url: own.url, method: 'GET', webContentsId: 1, frame: { url: appUrl(root) }, requestHeaders: {} }, value => { result = value })
    assert.equal(Boolean(result.requestHeaders[token.TOKEN_HEADER]), root === newRoot)
    receive({ url: appUrl(root), resourceType: 'mainFrame', webContentsId: 1, responseHeaders: {} }, value => { result = value })
    assert.equal(Boolean(result.responseHeaders['Content-Security-Policy']), root === newRoot)
  }
})
