// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2226: stop a Python service (service-ensure.js started it) after a quiet period, so that one read-aloud
// does not keep Kokoro and its model in memory for the rest of the day. The next use starts it again.
// Whether work is running is the backend's answer (descriptor.inUse), asked by ServiceManager.stopIfIdle right before
// the stop; no answer counts as busy.
const { PACK_ID_BY_SERVICE } = require('./pysvc-runtime')

const DEFAULT_IDLE_MINUTES = 10
const CHECK_INTERVAL_MS = 60_000

/** AWD_SERVICE_IDLE_MINUTES: minutes without use before the stop; 0 = never stop. */
function idleMinutes(env = process.env) {
  const raw = String(env.AWD_SERVICE_IDLE_MINUTES || '').trim()
  const v = Number(raw)
  return raw !== '' && Number.isFinite(v) && v >= 0 ? v : DEFAULT_IDLE_MINUTES
}

function createIdleStopper({ services, idleMs = idleMinutes() * 60_000, now = Date.now, log = console }) {
  const last = new Map() // name -> { at, launch }

  const touch = (name) => { last.set(name, { at: now(), launch: services.getLaunch(name) }) }

  async function check(name) {
    if (!services.isRunning(name)) return
    const seen = last.get(name)
    // started some other way (component page, model download): its clock starts now
    if (!seen || seen.launch !== services.getLaunch(name)) return touch(name)
    if (now() - seen.at < idleMs) return
    const r = await services.stopIfIdle(name, () => last.get(name) === seen)
    if (r.stopped) log.log(`[${name}] stopped after ${Math.round(idleMs / 60_000)} idle minutes`)
    else if (r.busy) touch(name)
  }

  async function tick() {
    if (!idleMs) return
    await Promise.all(Object.keys(PACK_ID_BY_SERVICE).map((name) =>
      check(name).catch((e) => log.error(`[${name}] idle stop failed`, e))))
  }

  return { touch, tick }
}

module.exports = { createIdleStopper, idleMinutes, DEFAULT_IDLE_MINUTES, CHECK_INTERVAL_MS }
