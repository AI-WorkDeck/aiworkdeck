// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// plans-bridge.js — coordinates ChatGPT / Claude plan CLI status, sign-in, and delivery to the owned backend (dev-board#2863).
//
// Emails and plan names stay inside the desktop process and settings UI; PUT /api/desktop/own-ai/plans carries only
// `{ command, env, batch, home, version, state, profileId, loginGeneration, stateRevision }` per plan, plus optional
// `restart`, `otherProfiles`, `rechecked`, and per-operation `suspension` (which returns a structured
// `suspensionReceipt` with `{ provider, id, profileId, loginGeneration, stateRevision, state, attempt, ackStatus, confirmed }`).
// Never sends any email, token, or user content.
const fsp = require('node:fs/promises')
const { PLAN_PROVIDERS, getPlanHomeDir, isPlanProvider } = require('./plan-programs')
const { createPlanSignInManager } = require('./plan-sign-in')

const PLANS_ROUTE = '/api/desktop/own-ai/plans'
const PLAN_REPORTED_CODES = Object.freeze([
  'not_installed',
  'outdated',
  'broken',
  'sign_in_failed',
  'sign_in_timeout',
  'status_check_failed',
  'busy',
  'unknown-provider',
])

function fail(code) {
  return Object.assign(new Error(`own AI plan: ${code}`), { code })
}

function createOwnAiPlansBridge({
  dataDir,
  control,
  openExternal,
  appVersion = '0.0.0',
  retryDelayMs = 1000,
  statusWaitMs = 3000, // how long the settings page waits for a first check before it shows "checking"
  signInManager = null,
  signInOptions = {},
} = {}) {
  let delivered = false
  let dirty = false // something changed that has not been handed over yet
  let holding = 0 // backendReady() makes one delivery for all its checks
  let disposed = false
  let deliverQueue = Promise.resolve()
  const checks = new Map() // provider -> the check now running
  const checked = new Set() // providers looked at since the app started
  const waitingSignIns = new Map() // provider -> { cancelled } while a sign-in waits for a running check
  const restart = new Map() // provider -> token; signed in to again, the backend must end its old process
  const rechecked = new Map() // provider -> token; user clicked Recheck and it succeeded, backend clears usageLimited

  const manager = signInManager || createPlanSignInManager({
    dataDir,
    openExternal,
    appVersion,
    ...signInOptions,
    onStateChange: async (provider, { reason, ticket } = {}) => {
      dirty = true
      if (reason === 'profile_switch' || manager.getBackendPayload().plans[provider].state !== 'ok') {
        restart.delete(provider)
        rechecked.delete(provider)
      }
      if (reason === 'suspend') return deliverSuspension(ticket).catch(() => rejectedReceipt(ticket, 'unreachable'))
      if (reason === 'sign_in') restart.set(provider, {})
      if (reason !== 'recheck') {
        checked.add(provider)
        await rememberSignIn(provider, reason)
      }
      await deliverIfNeeded()
    },
  })

  // An empty file next to the plan's private folder says "this user signed in to this plan". App start looks only at
  // those plans, so nobody else has Codex or Claude Code started for them. It holds no account information.
  const markerPath = (provider) => `${getPlanHomeDir(dataDir, provider)}.signed-in`
  async function rememberSignIn(provider, reason) {
    if (!dataDir) return
    const plan = manager.getPlansStatus()[provider]
    try {
      if (plan.signedIn || plan.profiles?.length > 1) await fsp.writeFile(markerPath(provider), '', { mode: 0o600 })
      else if (reason === 'sign_out' || (plan.program === 'ok' && plan.authStatus !== 'unknown')) {
        await fsp.rm(markerPath(provider), { force: true })
      }
    } catch { /* the next look at the settings page finds the plan again */ }
  }
  async function wasSignedIn(provider) {
    if (!dataDir) return false
    try {
      await fsp.access(markerPath(provider))
      return true
    } catch (err) {
      return err?.code !== 'ENOENT'
    }
  }

  function rejectedReceipt(ticket, ackStatus = 'rejected') {
    if (!ticket || typeof ticket !== 'object') {
      return Object.freeze({ ackStatus, confirmed: false })
    }
    const profileId = ticket.profileId || ticket.id
    return Object.freeze({
      provider: ticket.provider,
      id: ticket.id,
      profileId,
      loginGeneration: ticket.loginGeneration,
      stateRevision: ticket.stateRevision,
      state: ticket.state,
      attempt: ticket.attempt,
      ackStatus,
      confirmed: false,
    })
  }

  function parseSuspensionReceipt(ticket, response) {
    if (!ticket || typeof ticket !== 'object') return rejectedReceipt(ticket, 'rejected')
    if (!response) return rejectedReceipt(ticket, 'unreachable')
    if (response.status !== 200 || !response.body || typeof response.body !== 'object') {
      return rejectedReceipt(ticket, 'rejected')
    }
    const raw = response.body.suspensionReceipt && typeof response.body.suspensionReceipt === 'object'
      ? response.body.suspensionReceipt
      : response.body
    const expectedProfileId = ticket.profileId || ticket.id
    const actualProfileId = raw.profileId ?? raw.id
    const matched = raw.confirmed === true
      && raw.ackStatus === 'confirmed'
      && raw.provider === ticket.provider
      && actualProfileId === expectedProfileId
      && (raw.id === undefined || raw.id === ticket.id)
      && raw.loginGeneration === ticket.loginGeneration
      && raw.stateRevision === ticket.stateRevision
      && raw.state === ticket.state
      && raw.attempt === ticket.attempt
    if (!matched) {
      const ackStatus = typeof raw.ackStatus === 'string' && raw.ackStatus && raw.ackStatus !== 'confirmed'
        ? raw.ackStatus
        : 'rejected'
      return rejectedReceipt(ticket, ackStatus)
    }
    return Object.freeze({
      provider: raw.provider,
      id: ticket.id,
      profileId: expectedProfileId,
      loginGeneration: raw.loginGeneration,
      stateRevision: raw.stateRevision,
      state: raw.state,
      attempt: raw.attempt,
      ackStatus: 'confirmed',
      confirmed: true,
    })
  }

  const deliverPlans = (suspensionTicket = null) => {
    const next = deliverQueue.then(async () => {
      if (disposed) return suspensionTicket ? rejectedReceipt(suspensionTicket, 'cancelled') : false
      delivered = false
      dirty = false
      const sent = [...restart]
      const sentRechecked = [...rechecked]
      const payload = manager.getBackendPayload()
      if (sent.length) payload.restart = sent.map(([provider]) => provider)
      if (sentRechecked.length) payload.rechecked = sentRechecked.map(([provider]) => provider)
      if (suspensionTicket && typeof suspensionTicket === 'object') {
        payload.suspension = {
          provider: suspensionTicket.provider,
          profileId: suspensionTicket.profileId || suspensionTicket.id,
          loginGeneration: suspensionTicket.loginGeneration,
          stateRevision: suspensionTicket.stateRevision,
          state: suspensionTicket.state,
          attempt: suspensionTicket.attempt,
        }
      }
      const response = await control('PUT', PLANS_ROUTE, payload)
      delivered = response?.status === 204 || response?.status === 200
      if (delivered) {
        for (const [provider, token] of sent) if (restart.get(provider) === token) restart.delete(provider)
        for (const [provider, token] of sentRechecked) if (rechecked.get(provider) === token) rechecked.delete(provider)
      }
      if (suspensionTicket !== null) {
        return parseSuspensionReceipt(suspensionTicket, response)
      }
      return delivered
    })
    deliverQueue = next.catch(() => {})
    return next
  }

  const deliverSuspension = (ticket) => {
    if (!ticket || typeof ticket !== 'object') {
      // Even when local persistence failed to create a ticket, still push the revoked table to the backend.
      return deliverPlans().then(() => rejectedReceipt(ticket, 'rejected'), () => rejectedReceipt(ticket, 'unreachable'))
    }
    return deliverPlans(ticket)
  }

  /** Nothing half-known is handed over: while a check runs, its end takes care of the delivery. */
  async function deliverIfNeeded() {
    if (holding || checks.size || (delivered && !dirty && !restart.size && !rechecked.size)) return
    await deliverPlans()
  }

  /** Look at one plan's program and sign-in state; a second caller joins the check already running. */
  function check(provider, { explicit = false } = {}) {
    const running = checks.get(provider)
    if (running) return running
    const next = (async () => {
      let succeeded = false
      try {
        await manager.recheck(provider)
        checked.add(provider)
        await rememberSignIn(provider, 'recheck')
        const plan = manager.getPlansStatus()[provider]
        succeeded = Boolean(plan && plan.authStatus !== 'unknown' && plan.lastError !== 'status_check_failed' && plan.lastError !== 'signed_out')
      } finally {
        checks.delete(provider)
      }
      if (explicit && succeeded) {
        rechecked.set(provider, {})
        dirty = true
      }
      await deliverIfNeeded()
    })()
    checks.set(provider, next)
    return next
  }

  const checksSettled = () => Promise.allSettled([...checks.values()])

  function snapshot() {
    const plans = manager.getPlansStatus()
    for (const provider of checks.keys()) plans[provider] = { ...plans[provider], checking: true }
    for (const [provider, ticket] of waitingSignIns) {
      if (!ticket.cancelled) plans[provider] = { ...plans[provider], signingIn: true }
    }
    // Still checking is not a failed hand-over.
    return { plans, delivered: delivered || checks.size > 0 }
  }

  return {
    /** What is known right now, without waiting for any program. */
    snapshot,
    async status() {
      const known = manager.getPlansStatus()
      for (const provider of PLAN_PROVIDERS) {
        if (checked.has(provider) || known[provider]?.signingIn || waitingSignIns.has(provider)) continue
        check(provider).catch(() => {}) // busy or closing: the next look tries again
      }
      if (checks.size) {
        let timer
        await Promise.race([checksSettled(), new Promise((resolve) => { timer = setTimeout(resolve, statusWaitMs) })])
        clearTimeout(timer)
      }
      await deliverIfNeeded()
      return snapshot()
    },
    async planSignIn(provider, add) {
      if (!isPlanProvider(provider)) throw fail('unknown-provider')
      const waiting = waitingSignIns.get(provider)
      if (waiting && !waiting.cancelled) throw fail('busy')
      const ticket = { cancelled: false }
      waitingSignIns.set(provider, ticket)
      try {
        await checks.get(provider)?.catch(() => {})
      } finally {
        if (waitingSignIns.get(provider) === ticket) waitingSignIns.delete(provider)
      }
      if (!ticket.cancelled) {
        const plan = manager.getPlansStatus()[provider]
        // A delayed click from a stale settings page cannot replace a login that just completed.
        if (add === false && (plan.signedIn || plan.authStatus === 'unknown')) throw fail('busy')
        await manager.signIn(provider, { add: add === true })
      }
      return snapshot()
    },
    async planSwitchProfile(provider, id) {
      if (!isPlanProvider(provider)) throw fail('unknown-provider')
      if (waitingSignIns.has(provider)) throw fail('busy')
      await checks.get(provider)?.catch(() => {})
      await manager.switchProfile(provider, id)
      await deliverIfNeeded()
      return snapshot()
    },
    async planCancelSignIn(provider) {
      const waiting = waitingSignIns.get(provider)
      if (waiting) waiting.cancelled = true
      await manager.cancelSignIn(provider)
      return snapshot()
    },
    async planSignOut(provider) {
      await checks.get(provider)?.catch(() => {})
      await manager.signOut(provider)
      await deliverIfNeeded()
      return snapshot()
    },
    async planRecheck(provider) {
      await checks.get(provider)?.catch(() => {})
      await check(provider, { explicit: true })
      if (checks.size) {
        await checksSettled()
        await deliverIfNeeded()
      }
      return snapshot()
    },
    /** Plan use for the accounts signed in to, as the official program reports it. Stays on this computer. */
    planUsage: async () => ({ usage: await manager.usage() }),
    /** Every new backend child starts without plan paths. Only plans this user signed in to are looked at here. */
    async backendReady() {
      delivered = false
      holding++
      try {
        await Promise.all(PLAN_PROVIDERS.map(async (provider) => {
          if (await wasSignedIn(provider)) await check(provider).catch(() => {})
        }))
        await checksSettled()
      } finally {
        holding--
      }
      for (let attempt = 0; attempt < 3; attempt++) {
        // eslint-disable-next-line no-await-in-loop
        if (await deliverPlans()) return true
        // eslint-disable-next-line no-await-in-loop
        await new Promise((resolve) => setTimeout(resolve, retryDelayMs))
      }
      return false
    },
    dispose: () => {
      disposed = true
      return manager.dispose()
    },
    waitForSignIn: (provider) => manager.waitForSignIn(provider),
    isDelivered: () => delivered,
  }
}

module.exports = {
  PLANS_ROUTE,
  PLAN_REPORTED_CODES,
  createOwnAiPlansBridge,
}
