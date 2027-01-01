// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Server maintenance for the workbench (dev-board#3198); the rules are in shared/maintenance.mjs.
// Browser: the page talks to the server itself, so every answer counts and the probe is the public readiness check.
// Desktop: the page only talks to this computer's backend, which watches the remote servers and reports them at
// /api/desktop/maintenance. An ordinary local answer says nothing about them, so only that endpoint ends the state.
import { reactive } from 'vue'
import { i18n, t } from '@/i18n'
import { getApiBaseUrl } from '@/services/api.js'
import { isDesktopHost } from '@/services/host.js'
import { createMaintenanceMonitor, describeMaintenance } from '../../../shared/maintenance.mjs'

/** Fired on window when a server under maintenance answers normally again. */
export const SERVER_RECOVERED_EVENT = 'awd:server-recovered'

const REMOTE = 'remote' // the desktop's one key for all servers its backend watches
const LOCAL_RECHECK_SECONDS = 30
const PROBE_TIMEOUT_MS = 10000

export const serverMaintenance = reactive({ active: false, until: null, key: 'maintenance', time: '' })
const bases = new Set()

const localeCode = () => i18n.global.locale?.value || i18n.global.locale
const describe = (until) => describeMaintenance(until, localeCode())

const monitor = createMaintenanceMonitor({
  async probe(base) {
    const desktop = base === REMOTE
    const url = desktop ? getApiBaseUrl().replace(/\/$/, '') + '/api/desktop/maintenance' : base + '/api/health/ready'
    const response = await fetch(url, { cache: 'no-store', credentials: 'omit', signal: AbortSignal.timeout(PROBE_TIMEOUT_MS) })
    if (!desktop) return { status: response.status, body: await response.text(), retryAfter: response.headers.get('Retry-After') }
    if (!response.ok) throw new Error('local backend not ready')
    const { maintenance } = await response.json()
    return { status: maintenance ? 503 : 200, body: { maintenance }, retryAfter: LOCAL_RECHECK_SECONDS }
  },
  onChange(base, state) {
    if (state) bases.add(base)
    else bases.delete(base)
    const states = [...bases].map((b) => monitor.current(b)).filter(Boolean)
    serverMaintenance.active = states.length > 0
    // A server without a time makes the whole estimate unknown
    serverMaintenance.until = states.length && states.every((s) => s.until) ? Math.max(...states.map((s) => s.until)) : null
    Object.assign(serverMaintenance, describe(serverMaintenance.until))
    if (!state && typeof window !== 'undefined') window.dispatchEvent(new CustomEvent(SERVER_RECOVERED_EVENT))
  },
})

export function maintenanceText() {
  return t('errors.' + serverMaintenance.key, { time: serverMaintenance.time })
}

/** Run fn each time a server comes back from maintenance; returns the unsubscribe function. */
export function onServerRecovered(fn) {
  if (typeof window === 'undefined') return () => {}
  window.addEventListener(SERVER_RECOVERED_EVENT, fn)
  return () => window.removeEventListener(SERVER_RECOVERED_EVENT, fn)
}

/** For places that say "cannot reach …": the maintenance text while there is one, else their own words. */
export const unreachableText = (otherwise) => serverMaintenance.active ? maintenanceText() : otherwise

/** The page's own server is under maintenance. On the desktop that server is this computer, which never is. */
export const pageServerDown = () => serverMaintenance.active && !isDesktopHost()

function maintenanceError(until) {
  const { key, time } = describe(until)
  return Object.assign(new Error(t('errors.' + key, { time })), { name: 'MaintenanceError', status: 503, maintenance: { until } })
}

// dev-board#3198: the server took the request and broke off before answering (HTTP 502 from the proxy). A request
// that creates, changes or charges for something may have been carried out, so nothing sends it again by itself.
// These POSTs only read; for them, as for GET, a 502 stays an ordinary error.
const READ_ONLY_POST = new RegExp('/api/(auth/|skills/import/(skill-md/preview|tabular-skill)|sensitive/preview|storage/version-space/check'
  + '|projects/[^/]+/(search|archive/verify)|cloud/projects/[^/]+/check|mobile-receive/(check|connection-check)'
  + '|plugins/[^/]+/(bid-leads/status|projects/[^/]+/docs/[^/]+/get)'
  + '|mcp/(connections/[^/]+/test|import/preview)|connectors/courtlistener/test|account/captcha-challenge)(?=[/?]|$)|/completion/lookup(?=[/?]|$)')

function changesSomething(url, method) {
  const verb = String(method || 'GET').toUpperCase()
  return !['GET', 'HEAD', 'OPTIONS'].includes(verb) && !(verb === 'POST' && READ_ONLY_POST.test(String(url)))
}

function maybeProcessedError(url, status, data, method) {
  let body = data
  if (status === 502 && typeof body === 'string') { try { body = JSON.parse(body) } catch { /* the proxy's own page */ } }
  const marked = !!body && typeof body === 'object' && body.reason === 'maybe_processed' && body.code !== 0
  if (status === 502) {
    if (!changesSomething(url, method)) {
      // Nothing was changed: an ordinary failure, without the proxy's sentence about checking first
      return marked ? Object.assign(new Error(t('common.requestFailedWithStatus', { status })), { status }) : null
    }
  } else if (!marked) return null
  // A sentence of the server's own is kept, it is no less uncertain; the proxy's bare words or page get ours
  const own = !marked && typeof body?.message === 'string' && !/^\s*(502\s+)?(bad gateway\s*)?$/i.test(body.message) ? body.message : ''
  return Object.assign(new Error(own || t('errors.maybeProcessed')),
    { name: 'MaybeProcessedError', status: 502, maybeProcessed: true }, own ? { data: body } : null)
}

function baseOf(url) {
  const at = String(url).indexOf('/api/')
  if (at < 0) return null
  return at === 0 ? (typeof location === 'undefined' ? null : location.origin) : String(url).slice(0, at)
}

const headerOf = (headers, name) => typeof headers?.get === 'function'
  ? headers.get(name) : headers?.[name] ?? headers?.[name.toLowerCase()]

/**
 * Feed one HTTP answer. Returns the error to reject with when the server is under maintenance, or when it broke off a
 * request that may have been carried out (pass the method); otherwise null.
 */
export function noteAnswer(url, status, data, headers, method) {
  return noteMaintenance(url, status, data, headers) || maybeProcessedError(url, status, data, method)
}

function noteMaintenance(url, status, data, headers) {
  if (isDesktopHost()) {
    // Either the remote answer passed through as is, or the local backend's own envelope says why it failed
    const envelope = data && typeof data === 'object' && data.reason === 'maintenance' && data.code !== 0
    const found = status === 503 ? monitor.note(REMOTE, status, data, LOCAL_RECHECK_SECONDS) : null
    if (found) return maintenanceError(found.until)
    if (!envelope) return null
    const known = monitor.current(REMOTE)
      || monitor.note(REMOTE, 503, { maintenance: { until: data.maintenanceUntil } }, LOCAL_RECHECK_SECONDS)
    return maintenanceError(known.until)
  }
  const base = baseOf(url)
  const found = base && monitor.note(base, status, data, headerOf(headers, 'Retry-After'))
  return found ? maintenanceError(found.until) : null
}

const bodyMatters = (status) => status === 503 || status === 502

/** The same for a fetch Response; reads the body only when it decides something. */
export async function noteResponse(url, response, method) {
  return noteAnswer(url, response.status, bodyMatters(response.status) ? await response.clone().text() : null, response.headers, method)
}

/** The same for a finished XMLHttpRequest that answers with text. */
export function noteXhr(url, xhr, method) {
  let text = null
  if (bodyMatters(xhr.status)) { try { text = xhr.responseText } catch { /* binary responseType */ } }
  return noteAnswer(url, xhr.status, text, { get: (name) => xhr.getResponseHeader(name) }, method)
}

/** Ask again now: Retry was pressed, or the window came back to the foreground. */
export function retryMaintenance() {
  return Promise.all([...bases].map((base) => monitor.retryNow(base)))
}

/** Desktop only: picks up maintenance that background work (sync, phone transfer) ran into while nobody clicked. */
export async function checkRemoteMaintenance() {
  if (!isDesktopHost() || serverMaintenance.active) return
  try {
    const response = await fetch(getApiBaseUrl().replace(/\/$/, '') + '/api/desktop/maintenance', { cache: 'no-store', signal: AbortSignal.timeout(PROBE_TIMEOUT_MS) })
    const { maintenance } = response.ok ? await response.json() : {}
    if (maintenance) monitor.note(REMOTE, 503, { maintenance }, LOCAL_RECHECK_SECONDS)
  } catch { /* the local backend has its own status line */ }
}

if (typeof document !== 'undefined' && typeof window !== 'undefined') {
  document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') retryMaintenance() })
  window.addEventListener('online', () => retryMaintenance())
}
