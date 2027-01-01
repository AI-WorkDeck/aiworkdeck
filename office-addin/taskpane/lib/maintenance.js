// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Server maintenance for the task pane (dev-board#3198); the rules are in shared/maintenance.mjs.
// The pane talks to one server at a time, straight from the page, so every answer from it counts.
import { reactive } from 'vue'
import { t, getLangTag } from './i18n.js'
import { createMaintenanceMonitor, describeMaintenance } from '../../../shared/maintenance.mjs'

const PROBE_TIMEOUT_MS = 10000

export const serverMaintenance = reactive({ active: false, until: null, key: 'maintenance', time: '' })
let currentBase = null
const recoveredHandlers = new Set()

const monitor = createMaintenanceMonitor({
  async probe(base) {
    // No AbortSignal.timeout: old WPS webviews lack it
    const controller = typeof AbortController === 'function' ? new AbortController() : null
    let timer
    const timeout = new Promise((_, reject) => {
      timer = setTimeout(() => { controller?.abort(); reject(new Error('timeout')) }, PROBE_TIMEOUT_MS)
    })
    const ask = async () => {
      const response = await fetch(base + '/api/health/ready', { cache: 'no-store', credentials: 'omit', signal: controller?.signal })
      return { status: response.status, body: await response.text(), retryAfter: response.headers.get('Retry-After') }
    }
    try { return await Promise.race([ask(), timeout]) } finally { clearTimeout(timer) }
  },
  onChange(base, state) {
    if (state) currentBase = base
    else if (base !== currentBase) return // the pane has moved on to another server
    else currentBase = null
    serverMaintenance.active = Boolean(state)
    serverMaintenance.until = state?.until ?? null
    Object.assign(serverMaintenance, describeMaintenance(serverMaintenance.until, getLangTag()))
    if (!state) {
      for (const fn of [...recoveredHandlers]) {
        try { fn() } catch (e) { console.error('[Addin] recovery handler failed', e) }
      }
    }
  }
})

export function maintenanceText() {
  return t(serverMaintenance.key, { time: serverMaintenance.time })
}

/** Run fn each time the server comes back from maintenance; returns the unsubscribe function. */
export function onServerRecovered(fn) {
  recoveredHandlers.add(fn)
  return () => recoveredHandlers.delete(fn)
}

/** Feed one HTTP answer. Returns the error to throw when the server is under maintenance, otherwise null. */
export function noteAnswer(url, status, body, retryAfter) {
  const at = String(url).indexOf('/api/')
  if (at < 0) return null
  const base = String(url).slice(0, at)
  const found = monitor.note(base, status, body, retryAfter)
  if (!found) {
    // Another server answers: the user switched, so the old one no longer matters
    if (currentBase !== null && currentBase !== base && status) monitor.note(currentBase, 200)
    return null
  }
  const { key, time } = describeMaintenance(found.until, getLangTag())
  return Object.assign(new Error(t(key, { time })), { name: 'MaintenanceError', status: 503, maintenance: found })
}

// The server took the request and broke off before answering (HTTP 502 from the proxy). One that creates, changes or
// charges for something may have been carried out: say so, and nothing sends it again by itself. These POSTs only read.
const READ_ONLY_POST = /\/api\/(auth\/|addin\/panes\/heartbeat)/

function onlyReads(url, options) {
  const verb = String(options?.method || 'GET').toUpperCase()
  return ['GET', 'HEAD', 'OPTIONS'].includes(verb) || verb === 'POST' && READ_ONLY_POST.test(String(url))
}

/**
 * fetch that rejects with a MaintenanceError while the server is under maintenance, and with a MaybeProcessedError when
 * it broke off a request that may have been carried out; everything else is unchanged.
 */
export async function maintenanceFetch(url, options) {
  const response = await fetch(url, options)
  let body = null
  if (response?.status === 503) {
    try { body = await response.clone().text() } catch { /* unreadable: an ordinary 503 */ }
  }
  const error = noteAnswer(url, response?.status, body, response?.headers?.get?.('Retry-After'))
  if (error) throw error
  if (response?.status !== 502) return response
  let answer = null
  try { answer = JSON.parse(await response.clone().text()) } catch { /* the proxy's own page */ }
  const marked = answer?.reason === 'maybe_processed'
  // Reading: an ordinary 502, without the proxy's sentence about checking first
  if (onlyReads(url, options)) return marked ? new Response(null, { status: 502 }) : response
  // A sentence of the server's own is kept, it is no less uncertain; the proxy's bare words or page get ours
  const own = !marked && typeof answer?.message === 'string' && !/^\s*(502\s+)?(bad gateway\s*)?$/i.test(answer.message) ? answer.message : ''
  throw Object.assign(new Error(own || t('maybeProcessed')),
    { name: 'MaybeProcessedError', status: 502, maybeProcessed: true }, own ? { data: answer } : null)
}

/** Ask again now: Retry was pressed, or the pane came back to the foreground. */
export function retryMaintenance() {
  return currentBase === null ? Promise.resolve() : monitor.retryNow(currentBase)
}

if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') retryMaintenance() })
}
if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
  window.addEventListener('online', () => retryMaintenance())
}
