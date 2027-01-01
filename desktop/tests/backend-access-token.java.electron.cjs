// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Hidden native acceptance of the production launcher + real Java backend. Synthetic profile only.
const { app, BrowserWindow } = require('electron')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const http = require('node:http')
const crypto = require('node:crypto')
const assert = require('node:assert/strict')
const { once } = require('node:events')
const access = require('../main/services/backend-access-token')
const backend = require('../main/services/backend-service')
const { ServiceManager } = require('../main/services/service-manager')
const { BackendSupervisor } = require('../main/services/backend-supervisor')
const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-java-isolation-'))
for (const name of ['home', 'appData', 'userData', 'sessionData', 'logs', 'crashDumps', 'temp']) {
  fs.mkdirSync(path.join(root, name)); app.setPath(name, path.join(root, name))
}
const source = process.env.AWD_TEST_BACKEND_JAR || path.resolve(__dirname, '../../backend/target/backend-0.0.1-SNAPSHOT.jar')
assert.ok(fs.existsSync(source), 'Build the candidate backend jar first')
fs.mkdirSync(path.join(root, 'backend', 'target'), { recursive: true })
const jar = path.join(root, 'backend/target/backend-0.0.1-SNAPSHOT.jar')
fs.copyFileSync(source, jar)
Object.assign(process.env, { SPRING_PROFILES_ACTIVE: 'desktop', STORAGE_LOCAL_ROOT_PATH: path.join(root, 'storage'),
  SPRING_DATASOURCE_URL: `jdbc:h2:file:${path.join(root, 'database')};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;WRITE_DELAY=0`,
  NETWORK_PROXY_AUTO_REFRESH: 'false', AI_PLUGINS_DIR: path.join(root, 'plugins'), AWD_DISABLE_UPDATES: '1' })
delete process.env.CHECKBA_BACKEND_PORT
const manager = new ServiceManager({ packaged: false, projectRoot: root, dataDir: path.join(root, 'data'), awdHome: path.join(root, 'home') })
const descriptor = backend.createBackendDescriptor()
const commands = descriptor.commands
// Select the installed JDK explicitly; all args, token transport and probes are production code.
descriptor.commands = ctx => commands(ctx).map(spec => ({ ...spec, cmd: process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : spec.cmd }))
descriptor.startTimeoutMs = () => 180000
manager.register(descriptor)
const supervisor = new BackendSupervisor(manager, () => {})
const rows = []
let window, foreign, port
app.on('window-all-closed', () => {})
const watchdog = setTimeout(() => finish(2), 480000)
function request(method, route, headers = {}, body) {
  const payload = body && method !== 'GET' ? JSON.stringify(body) : undefined
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, path: route, method, headers: { 'Content-Type': 'application/json', ...(payload ? { 'Content-Length': Buffer.byteLength(payload) } : {}), ...headers }, timeout: 10000 }, response => {
      let value = ''; response.on('data', chunk => { value += chunk }); response.on('end', () => {
        let json; try { json = JSON.parse(value) } catch {}
        resolve({ status: response.statusCode, json })
      })
    })
    req.on('error', reject); req.on('timeout', () => req.destroy(new Error('request timeout')))
    req.end(payload)
  })
}
async function check(label, method, route, headers, expected, body) {
  const response = await request(method, route, headers, body)
  rows.push({ label, method, status: response.status })
  assert.equal(response.status, expected, label)
  return response.json
}
async function finish(code) {
  clearTimeout(watchdog)
  supervisor.stop()
  if (window && !window.isDestroyed()) window.destroy()
  await manager.stopAll()
  if (foreign) await new Promise(resolve => foreign.close(resolve))
  console.log(JSON.stringify({ passed: code === 0, platform: process.platform, account: os.userInfo().username,
    shellPid: process.pid, profile: root, port, electron: process.versions.electron,
    jarSha256: crypto.createHash('sha256').update(fs.readFileSync(jar)).digest('hex'), hidden: true, rows }))
  app.exit(code)
}
app.whenReady().then(async () => {
  Object.assign(process.env, (await import('../../scripts/testing/local-backend.mjs')).localOnlyEnv())
  app.dock?.hide()
  // Occupy a preferred candidate with a legacy initialized response. It must never receive a token or stop request.
  let foreignRequests = 0
  foreign = http.createServer((req, response) => { foreignRequests++; assert.ok(!req.headers['x-awd-local-token']); response.end('{"initialized":true}') })
  await new Promise(resolve => foreign.listen(0, '127.0.0.1', resolve))
  // packaged selection uses the supplied chain; actual launch remains source-mode Java.
  descriptor.port = () => backend.allocateBackendPort({ packaged: true }, [foreign.address().port])
  await manager.allocatePorts(); port = manager.ports.backend
  assert.ok(port !== foreign.address().port)
  assert.ok((await manager.start('backend')).ok, 'owned Java launch')
  for (let i = 0; i < 120 && !await manager.checkHealth('backend'); i++) await new Promise(resolve => setTimeout(resolve, 1000))
  assert.ok(await manager.checkHealth('backend'), 'full Java readiness')
  const headers = { [access.TOKEN_HEADER]: access.LAUNCH_TOKEN }
  for (const method of ['GET', 'POST', 'PUT', 'DELETE']) {
    const route = method === 'GET' ? '/api/projects/my' : '/api/projects'
    for (const [label, credential] of [['missing', null], ['wrong', 'incorrect']]) {
      await check(`${method}-${label}`, method, route, credential ? { [access.TOKEN_HEADER]: credential } : {}, 403, { name: 'Uncreated synthetic project', projectType: 'BLANK' })
    }
  }
  await check('GET-correct', 'GET', '/api/projects/my', headers, 200)
  const project = await check('POST-correct', 'POST', '/api/projects', headers, 200, { name: 'Synthetic native isolation', projectType: 'BLANK' })
  assert.ok(project.id > 0)
  await check('PUT-correct', 'PUT', `/api/projects/${project.id}`, headers, 200, { name: 'Synthetic native update' })
  await check('cross-origin-write', 'POST', '/api/projects', { ...headers, Origin: 'https://evil.example' }, 403, { name: 'Uncreated' })
  await check('dns-rebinding', 'GET', '/api/projects/my', { ...headers, Host: `evil.example:${port}` }, 403)
  const issued = await check('issue-device', 'POST', '/api/auth/device-token/issue-local', headers, 200, { name: 'Synthetic Office' })
  assert.ok(issued.data?.token)
  await check('device-read', 'GET', '/api/projects/my', { 'X-Session-Id': issued.data.token, Origin: 'https://addin.aiworkdeck.com' }, 200)
  await check('device-write', 'PUT', `/api/projects/${project.id}`, { 'X-Session-Id': issued.data.token, Origin: 'https://addin.aiworkdeck.com' }, 200, { name: 'Synthetic device update' })
  await check('device-invalid', 'GET', '/api/projects/my', { 'X-Session-Id': 'awdt_invalid' }, 403)
  await check('device-not-desktop-control', 'POST', '/api/mcp-server/enable', { 'X-Session-Id': issued.data.token }, 403)
  await check('revoke-device', 'POST', `/api/auth/device-token/${issued.data.tokenId}/revoke`, headers, 200)
  await check('device-revoked', 'GET', '/api/projects/my', { 'X-Session-Id': issued.data.token }, 403)
  const mcp = await check('enable-mcp', 'POST', '/api/mcp-server/enable', headers, 200)
  await check('mcp-invalid', 'POST', '/mcp', { Authorization: 'Bearer awdm_invalid' }, 403, { jsonrpc: '2.0', id: 1, method: 'ping' })
  await check('mcp-correct', 'POST', '/mcp', { Authorization: 'Bearer ' + mcp.token }, 200, { jsonrpc: '2.0', id: 1, method: 'ping' })
  await check('disable-mcp', 'POST', '/api/mcp-server/disable', headers, 200)
  await check('mcp-revoked', 'POST', '/mcp', { Authorization: 'Bearer ' + mcp.token }, 403, { jsonrpc: '2.0', id: 1, method: 'ping' })
  const entry = path.join(root, 'index.html'); fs.writeFileSync(entry, '<title>Synthetic native isolation</title>')
  window = new BrowserWindow({ show: false, webPreferences: { sandbox: true, contextIsolation: true, webSecurity: true } })
  access.installBackendTokenInjection(window.webContents.session, { isBackendReady: () => manager.isBound('backend'), getPort: () => port, getMainWebContents: () => window.webContents, getAppContext: () => ({ appRoot: root }) })
  await window.loadFile(entry)
  const native = await window.webContents.executeJavaScript(`fetch('http://127.0.0.1:${port}/api/projects/my').then(r=>r.status)`)
  assert.equal(native, 200); rows.push({ label: 'native-main-read', status: native })
  const previous = manager.procs.get('backend'), exited = once(previous, 'exit')
  previous.kill('SIGKILL'); await exited
  assert.ok((await supervisor.recover()).ok, 'owned Java supervisor recovery')
  for (let i = 0; i < 120 && !await manager.checkHealth('backend'); i++) await new Promise(resolve => setTimeout(resolve, 1000))
  assert.ok(await manager.checkHealth('backend'))
  assert.ok(manager.procs.get('backend').pid !== previous.pid)
  rows.push({ label: 'supervisor-restart', previousPid: previous.pid, pid: manager.procs.get('backend').pid, status: 200 })
  await check('restart-keeps-launch-credential', 'GET', '/api/projects/my', headers, 200)
  const persisted = await check('restart-preserves-project', 'GET', `/api/projects/${project.id}`, headers, 200)
  assert.equal(persisted.id, project.id)
  await check('DELETE-correct', 'DELETE', `/api/projects/${project.id}`, headers, 200)
  assert.equal(foreignRequests, 0); rows.push({ label: 'foreign-listener-untouched', requests: foreignRequests })
}).then(() => finish(0)).catch(error => { console.error(error.message); return finish(1) })
