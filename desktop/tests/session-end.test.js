// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Windows shutdown and sign-out must let the backend close its database (dev-board#3130).
const { test } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { spawn } = require('node:child_process')
const { stopBackendBlocking } = require('../main/services/session-end')
const { TOKEN_HEADER, LAUNCH_TOKEN } = require('../main/services/backend-access-token')

// A stand-in backend in its own process: the main thread is blocked while it stops, so it cannot live in this one.
// It is started by a launcher that exits at once, so that it is reaped by the system and its pid really goes away.
const BACKEND = `
const http = require('node:http'), fs = require('node:fs')
const [out, closeMs] = process.argv.slice(2)
const server = http.createServer((req, res) => {
  fs.writeFileSync(out + '.request', JSON.stringify({ method: req.method, url: req.url, headers: req.headers }))
  res.writeHead(202).end()
  if (Number(closeMs) < 0) return
  server.close(); server.closeAllConnections()
  setTimeout(() => { fs.writeFileSync(out + '.closed', 'yes'); process.exit(0) }, Number(closeMs))
}).listen(0, '127.0.0.1', () => {
  fs.writeFileSync(out + '.tmp', JSON.stringify({ pid: process.pid, port: server.address().port }))
  fs.renameSync(out + '.tmp', out)
})
setTimeout(() => process.exit(0), 20000)
`

const LAUNCHER = `
require('node:child_process').spawn(process.execPath, process.argv.slice(1), { detached: true, stdio: 'ignore' }).unref()
`

async function backend(t, closeMs) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-session-end-'))
  const script = path.join(dir, 'backend.js')
  const out = path.join(dir, 'ready')
  fs.writeFileSync(script, BACKEND)
  spawn(process.execPath, ['-e', LAUNCHER, script, out, String(closeMs)], { stdio: 'ignore' })
  for (let i = 0; !fs.existsSync(out); i++) {
    assert.ok(i < 400, 'the stand-in backend did not start')
    await new Promise((r) => setTimeout(r, 25))
  }
  const { pid, port } = JSON.parse(fs.readFileSync(out, 'utf8'))
  t.after(() => {
    try { process.kill(pid, 'SIGKILL') } catch (_) { /* already gone */ }
    fs.rmSync(dir, { recursive: true, force: true })
  })
  const services = {
    ports: { backend: port },
    procs: new Map([['backend', { pid }]]),
    getLaunch: () => ({ controlToken: 'control' }),
    isRunning: () => true, isOwned: () => true, isBound: () => true,
  }
  return { services, out }
}

const posix = { skip: process.platform === 'win32' && 'the stand-in backend is only set up for macOS and Linux' }

test('waits until the backend process has gone, not only its port', posix, async (t) => {
  const { services, out } = await backend(t, 700)
  assert.equal(stopBackendBlocking(services, 10000), true)
  assert.equal(fs.readFileSync(out + '.closed', 'utf8'), 'yes')
  const request = JSON.parse(fs.readFileSync(out + '.request', 'utf8'))
  assert.equal(request.method + ' ' + request.url, 'POST /api/desktop/shutdown')
  assert.equal(request.headers['x-awd-backend-control-token'], 'control')
  assert.equal(request.headers[TOKEN_HEADER.toLowerCase()], LAUNCH_TOKEN)
})

test('gives up when the time is over and says so', posix, async (t) => {
  const { services } = await backend(t, -1)
  const startedAt = Date.now()
  assert.equal(stopBackendBlocking(services, 600), false)
  assert.ok(Date.now() - startedAt < 5000)
})

test('asks nobody when no backend of ours is listening', () => {
  assert.equal(stopBackendBlocking(null), true)
  assert.equal(stopBackendBlocking({ isRunning: () => false }), true)
  // Still starting: something else may hold the port.
  assert.equal(stopBackendBlocking({
    isRunning: () => true, isOwned: () => true, isBound: () => false, getLaunch: () => ({ controlToken: 'control' }),
  }), false)
})
