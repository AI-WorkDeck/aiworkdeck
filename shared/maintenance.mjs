// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Server maintenance (dev-board#3198), shared by the workbench and the Office/WPS add-in.
// A server under maintenance answers HTTP 503 with a body that carries a `maintenance` object:
//   {"code":503,"maintenance":{"until":"2027-01-03T01:40:00+08:00"|null},"message":"…"}
// A 503 without that object is an ordinary server error, and only 401/4010 mean the sign-in expired.

const MIN_WAIT = 30, MAX_WAIT = 300, DEFAULT_WAIT = 60 // seconds
const LONGEST_TIMER = 2 ** 31 - 1

/** @returns {{until: number|null}|null} epoch milliseconds, or null when the answer is not a maintenance answer */
export function parseMaintenance(status, body) {
  if (Number(status) !== 503) return null
  let data = body
  if (typeof data === 'string') {
    try { data = JSON.parse(data) } catch { return null }
  }
  const m = data && typeof data === 'object' ? data.maintenance : null
  if (!m || typeof m !== 'object' || Array.isArray(m)) return null
  // Without a time zone the instant is ambiguous, so it counts as "no time given"
  const at = typeof m.until === 'string' && /(?:Z|[+-]\d{2}:?\d{2})$/i.test(m.until) ? Date.parse(m.until) : NaN
  return { until: Number.isFinite(at) ? at : null }
}

/** Which sentence to show. `time` is in the reader's own time zone; a time already past is never shown. */
export function describeMaintenance(until, locale, now = Date.now(), timeZone) {
  if (!Number.isFinite(until) || until <= now) return { key: 'maintenance', time: '' }
  const clock = { hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZone }
  const day = (at) => new Intl.DateTimeFormat('en-CA', { year: 'numeric', month: '2-digit', day: '2-digit', timeZone }).format(at)
  if (day(until) === day(now)) return { key: 'maintenanceAt', time: new Intl.DateTimeFormat(locale, clock).format(until) }
  return { key: 'maintenanceOn', time: new Intl.DateTimeFormat(locale, { month: 'short', day: 'numeric', ...clock }).format(until) }
}

/** Milliseconds until the next probe: Retry-After within 30–300 s (60 s by default), spread by ±20%. */
export function maintenanceRetryDelay(retryAfter, random = Math.random) {
  const asked = /^\s*\d+\s*$/.test(String(retryAfter ?? '')) ? Number(retryAfter) : DEFAULT_WAIT
  return Math.round(Math.min(MAX_WAIT, Math.max(MIN_WAIT, asked)) * 1000 * (0.8 + random() * 0.4))
}

/**
 * In-memory maintenance state per server. While a server is under maintenance exactly one probe is
 * scheduled for it, however many requests fail meanwhile.
 * @param {(base: string) => Promise<{status:number, body?:unknown, retryAfter?:unknown}>} probe rejects when there is no HTTP answer
 * @param {(base: string, state: {until:number|null}|null) => void} onChange null means the server is back
 */
export function createMaintenanceMonitor({
  probe, onChange = () => {}, now = Date.now, random = Math.random,
  setTimer = (fn, ms) => setTimeout(fn, ms), clearTimer = (id) => clearTimeout(id),
}) {
  const servers = new Map()

  function schedule(base, entry) {
    clearTimer(entry.timer)
    entry.timer = setTimer(() => run(base, entry), maintenanceRetryDelay(entry.retryAfter, random))
  }

  async function run(base, entry) {
    if (entry.probing || servers.get(base) !== entry) return
    entry.probing = true
    clearTimer(entry.timer)
    let answer = null
    try { answer = await probe(base) } catch { /* no network or timed out: not a sign of recovery */ }
    entry.probing = false
    if (servers.get(base) !== entry) return
    if (answer) note(base, answer.status, answer.body, answer.retryAfter)
    if (servers.get(base) === entry) schedule(base, entry)
  }

  /** Feed every HTTP answer here. Returns the maintenance state when the answer was a maintenance answer. */
  function note(base, status, body, retryAfter) {
    const found = parseMaintenance(status, body)
    let entry = servers.get(base)
    if (found) {
      const entered = !entry
      if (entered) { entry = {}; servers.set(base, entry) }
      entry.retryAfter = retryAfter
      if (entered) schedule(base, entry)
      if (entered || entry.until !== found.until) {
        entry.until = found.until
        // The announced time passing changes the sentence even if nothing else happens
        clearTimer(entry.expiry)
        const left = (found.until ?? 0) - now()
        if (left > 0 && left < LONGEST_TIMER) entry.expiry = setTimer(() => onChange(base, { until: entry.until }), left)
        onChange(base, { until: entry.until })
      }
      return { until: entry.until }
    }
    // A proxy that cannot reach the service (502/504) is not an answer from the service
    if (entry && status && status !== 502 && status !== 504) {
      servers.delete(base)
      clearTimer(entry.timer)
      clearTimer(entry.expiry)
      onChange(base, null)
    }
    return null
  }

  return {
    note,
    current(base) { const e = servers.get(base); return e ? { until: e.until } : null },
    /** Probe right away: the app came back to the foreground, or the user pressed Retry. */
    retryNow(base) {
      const entry = servers.get(base)
      return entry ? run(base, entry) : Promise.resolve()
    },
  }
}
