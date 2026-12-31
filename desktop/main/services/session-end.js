// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Windows shutdown and sign-out (dev-board#3130). Windows ends this process as soon as the 'session-end' handler
// returns, and gives the handler about five seconds. A promise would never be waited for, so the main thread blocks
// here while a worker asks the backend to close its database and watches its process go.
const { Worker } = require('node:worker_threads')
const accessToken = require('./backend-access-token')

const SESSION_END_WAIT_MS = 4500

const WORKER = `
const { workerData } = require('node:worker_threads')
const http = require('node:http')
const state = new Int32Array(workerData.shared)
const gone = () => { try { process.kill(workerData.pid, 0); return false } catch (e) { return e.code === 'ESRCH' } }
const req = http.request({ host: '127.0.0.1', port: workerData.port, path: '/api/desktop/shutdown', method: 'POST',
  headers: workerData.headers }, (res) => res.resume())
req.on('error', () => {})
req.end()
const timer = setInterval(() => {
  if (!gone()) return
  clearInterval(timer)
  Atomics.store(state, 0, 1)
  Atomics.notify(state, 0)
}, 25)
`

/**
 * Blocks until the backend this shell started has exited, or until the time is up.
 * The process is watched, not the port: the web server closes before the database does.
 * @returns {boolean} true when the backend is gone, or when there was none to stop
 */
function stopBackendBlocking(services, waitMs = SESSION_END_WAIT_MS) {
  if (!services?.isRunning('backend')) return true
  const token = services.getLaunch('backend')?.controlToken
  if (!token || !services.isOwned('backend') || !services.isBound('backend')) return false
  const shared = new SharedArrayBuffer(4)
  const worker = new Worker(WORKER, {
    eval: true,
    workerData: {
      shared,
      pid: services.procs.get('backend').pid,
      port: services.ports.backend,
      headers: { 'X-AWD-Backend-Control-Token': token, [accessToken.TOKEN_HEADER]: accessToken.LAUNCH_TOKEN },
    },
  })
  worker.on('error', () => {})
  const state = new Int32Array(shared)
  Atomics.wait(state, 0, 0, waitMs)
  worker.terminate()
  return Atomics.load(state, 0) === 1
}

module.exports = { stopBackendBlocking, SESSION_END_WAIT_MS }
