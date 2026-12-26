// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// plans-bridge.js — coordinates ChatGPT / Claude plan CLI status, sign-in, and delivery to the owned backend (dev-board#2863).
//
// Emails and plan names stay inside the desktop process and settings UI; PUT /api/desktop/own-ai/plans carries only
// `{ command, home, version, state }` and never any email, token, or user content.
const { createPlanSignInManager } = require('./plan-sign-in')

const PLANS_ROUTE = '/api/desktop/own-ai/plans'
const PLAN_REPORTED_CODES = Object.freeze([
  'not_installed',
  'outdated',
  'broken',
  'sign_in_failed',
  'sign_in_timeout',
  'busy',
  'unknown-provider',
])

function createOwnAiPlansBridge({
  dataDir,
  control,
  openExternal,
  appVersion = '0.0.0',
  retryDelayMs = 1000,
  signInManager = null,
  signInOptions = {},
} = {}) {
  let delivered = false
  let probedOnce = false
  let initialProbePromise = null
  let deliverQueue = Promise.resolve()

  const serializeDelivery = (run) => {
    const next = deliverQueue.then(run, run)
    deliverQueue = next.catch(() => {})
    return next
  }

  let manager = signInManager
  const deliverPlans = () =>
    serializeDelivery(async () => {
      delivered = false
      const payload = manager.getBackendPayload()
      const response = await control('PUT', PLANS_ROUTE, payload)
      delivered = response?.status === 204 || response?.status === 200
      return delivered
    })

  if (!manager) {
    manager = createPlanSignInManager({
      dataDir,
      openExternal,
      appVersion,
      ...signInOptions,
      onStateChange: () => deliverPlans(),
    })
  }

  async function ensureProbed() {
    if (probedOnce) return
    if (!initialProbePromise) {
      initialProbePromise = manager
        .recheckAll({ checkAuth: true })
        .then(() => {
          probedOnce = true
        })
        .finally(() => {
          initialProbePromise = null
        })
    }
    await initialProbePromise
  }

  return {
    async status() {
      await ensureProbed()
      if (!delivered) await deliverPlans()
      return { plans: manager.getPlansStatus(), delivered }
    },
    async planSignIn(provider) {
      await ensureProbed()
      const plans = await manager.signIn(provider)
      return { plans, delivered }
    },
    async planCancelSignIn(provider) {
      const plans = await manager.cancelSignIn(provider)
      return { plans, delivered }
    },
    async planSignOut(provider) {
      const plans = await manager.signOut(provider)
      await deliverPlans()
      return { plans, delivered }
    },
    async planRecheck(provider) {
      const plans = await manager.recheck(provider)
      probedOnce = true
      await deliverPlans()
      return { plans, delivered }
    },
    async backendReady() {
      await ensureProbed()
      for (let attempt = 0; attempt < 3; attempt++) {
        // eslint-disable-next-line no-await-in-loop
        if (await deliverPlans()) return true
        // eslint-disable-next-line no-await-in-loop
        await new Promise((resolve) => setTimeout(resolve, retryDelayMs))
      }
      return false
    },
    dispose: () => manager.dispose(),
    waitForSignIn: (provider) => manager.waitForSignIn(provider),
    isDelivered: () => delivered,
  }
}

module.exports = {
  PLANS_ROUTE,
  PLAN_REPORTED_CODES,
  createOwnAiPlansBridge,
}
