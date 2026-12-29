// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2226: the four Python services (pptx, mineru, kokoro, asr) are not started at launch. They start on
// first use, through one ensure function with two callers:
//   - the renderer (a person clicked): IPC checkba:service-ensure, `manual: true`, never held back by a backoff;
//   - the backend (LocalServiceStarter.java, before its requests): POST to a loopback-only endpoint with a
//     per-launch token, handed over as AWD_SERVICE_ENSURE_URL / AWD_SERVICE_ENSURE_TOKEN (backend-service.js).
//     Those count as automatic; when a click led to them, the backend says so first with POST /clicked.
// service-idle.js stops them again after a quiet period.
const http = require('http')
const crypto = require('crypto')
const { PACK_ID_BY_SERVICE, waitForServiceHealth } = require('./pysvc-runtime')

const TOKEN_HEADER = 'x-awd-service-ensure-token'
// Wait after the 1st, 2nd, 3rd, ... failed start in a row before an automatic caller may try again.
const BACKOFF_MS = [30_000, 60_000, 120_000, 300_000]
const MAX_BODY = 4096

/**
 * @param services   () => ServiceManager | null
 * @param onFailure  (name, error) => string  records the full cause, returns the sentence for the screen
 * @param onUse      (name) => void           a caller needs the service now (resets the idle clock)
 */
function createServiceEnsurer({ services, onFailure, onUse = () => {}, health = waitForServiceHealth, now = Date.now }) {
  const failures = new Map() // name -> { count, until, result }
  const inFlight = new Map() // name -> promise: callers that arrive during a start share it (and its one failure)
  const clickedDuringStart = new Set() // names a person asked for while a start was in flight
  const healthyLaunches = new WeakSet()

  async function start(mgr, name, manual) {
    try {
      const res = { ...await mgr.start(name) }
      // dev-board#2266: already running on an older pack (the user just updated it): restart onto the new one
      if (manual && res.ok && res.reused && (await mgr.restartIfPackChanged(name)).restarted) res.restarted = true
      delete res.launch // Child-process/overlay evidence stays in the main process, never Electron IPC.
      if (!res.ok) return { ...res, ok: false } // disabled: component not installed, nothing to back off from
      if (PACK_ID_BY_SERVICE[name] && !(await health(name, mgr.ports[name]))) {
        throw new Error('the service did not pass its HTTP startup check')
      }
      const launch = mgr.getLaunch(name)
      if (launch) healthyLaunches.add(launch)
      failures.delete(name)
      return { ...res, ok: true, validation: 'service-started' }
    } catch (e) {
      if (mgr.closing) return { ok: false, message: String(e && e.message ? e.message : e) }
      const count = (failures.get(name)?.count || 0) + 1
      const result = { ok: false, message: onFailure(name, e) }
      const wait = clickedDuringStart.has(name) ? 0 : BACKOFF_MS[Math.min(count, BACKOFF_MS.length) - 1]
      failures.set(name, { count, until: now() + wait, result })
      return result
    }
  }

  async function ensure(name, { manual = false } = {}) {
    const mgr = services()
    if (!mgr) return { ok: false, message: 'services not ready' }
    // The backend asks before every request. A child that already passed its health check is taken as it is: a
    // health or port probe can time out while the service is busy, and a restart would kill the work in it.
    if (!manual && mgr.isRunning(name) && !mgr.isBusy(name) && healthyLaunches.has(mgr.getLaunch(name))) {
      onUse(name)
      return { ok: true, reused: true }
    }
    if (inFlight.has(name)) return inFlight.get(name)
    const failed = failures.get(name)
    if (!manual && failed && now() < failed.until) return failed.result
    onUse(name)
    const promise = start(mgr, name, manual).finally(() => { inFlight.delete(name); clickedDuringStart.delete(name); onUse(name) })
    inFlight.set(name, promise)
    return promise
  }

  /** A person clicked in a place that reaches the service through the backend: its next request starts for real. */
  ensure.clicked = (name) => {
    const failed = failures.get(name)
    if (failed) failed.until = 0
    if (inFlight.has(name)) clickedDuringStart.add(name)
  }
  return ensure
}

/** Loopback endpoint for the backend: only POST /ensure and /clicked (ends the backoff, starts nothing), only with the launch token, only the four Python services. */
function startEnsureServer(ensure) {
  const token = crypto.randomBytes(32).toString('hex')
  const expected = Buffer.from(token)
  const server = http.createServer((req, res) => {
    const reply = (status, body) => {
      res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' })
      res.end(JSON.stringify(body))
    }
    const given = Buffer.from(String(req.headers[TOKEN_HEADER] || ''))
    if (given.length !== expected.length || !crypto.timingSafeEqual(given, expected)) return reply(403, {})
    if (req.method !== 'POST' || !['/ensure', '/clicked'].includes(req.url)) return reply(404, {})
    let raw = ''
    req.setEncoding('utf8')
    req.on('data', (chunk) => {
      raw += chunk
      if (raw.length > MAX_BODY) req.destroy()
    })
    req.on('end', async () => {
      let names
      try { names = JSON.parse(raw).names } catch (e) { names = null }
      if (!Array.isArray(names) || !names.length || names.some((n) => !Object.hasOwn(PACK_ID_BY_SERVICE, n))) {
        return reply(400, {})
      }
      if (req.url === '/clicked') {
        names.forEach(ensure.clicked)
        return reply(200, {})
      }
      const results = {}
      await Promise.all([...new Set(names)].map(async (name) => {
        const r = await ensure(name)
        results[name] = { ok: r.ok === true, disabled: r.disabled === true, message: r.message || '' }
      }))
      reply(200, { results })
    })
  })
  return new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => {
      server.unref()
      resolve({ url: `http://127.0.0.1:${server.address().port}/ensure`, token, close: () => server.close() })
    })
  })
}

module.exports = { createServiceEnsurer, startEnsureServer, BACKOFF_MS }
