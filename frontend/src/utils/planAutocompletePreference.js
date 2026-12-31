// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Plan-scoped autocomplete preference (dev-board#2863, PLANS-DECISIONS #1):
// - Subscription plans (ChatGPT Plan / Claude Plan) default autocomplete to OFF.
// - If the user explicitly turns it ON while using a plan, that choice is remembered separately.
// - Switching back to Official AI or API-key accounts restores the original preference untouched.

export const OWN_AI_PLAN_PROVIDERS = Object.freeze(['chatgpt-plan', 'claude-plan'])

export function isOwnAiPlanProvider(provider) {
  return OWN_AI_PLAN_PROVIDERS.includes(String(provider || '').toLowerCase())
}

export function writingPreferencesStorageKey(userId) {
  return `awd_writing_preferences_${userId || 'local'}`
}

/**
 * Read writing assistance preferences for `userId`.
 * `enabled` reflects the effective toggle for the current account mode (`isPlan`).
 * `standardEnabled` (default true) and `planEnabled` (default false) are stored separately.
 */
export function readWritingPreferences(storage, userId, { isPlan = false } = {}) {
  const key = writingPreferencesStorageKey(userId)
  let stored = null
  try {
    stored = storage?.get ? storage.get(key) : null
  } catch {
    stored = null
  }
  const obj = stored && typeof stored === 'object' ? stored : {}
  const standardEnabled = typeof obj.enabled === 'boolean' ? obj.enabled : true
  const planEnabled = typeof obj.planEnabled === 'boolean' ? obj.planEnabled : false
  return {
    enabled: isPlan ? planEnabled : standardEnabled,
    standardEnabled,
    planEnabled,
    localAuto: typeof obj.localAuto === 'boolean' ? obj.localAuto : false,
    learning: typeof obj.learning === 'boolean' ? obj.learning : true,
    hints: typeof obj.hints === 'boolean' ? obj.hints : true,
  }
}

/**
 * Persist writing preferences for `userId` without overwriting the other account mode's choice.
 * Throws if `storage.set` fails so callers can roll back cleanly.
 */
export function writeWritingPreferences(storage, userId, patch = {}, { isPlan = false } = {}) {
  const key = writingPreferencesStorageKey(userId)
  let rawStored = null
  try { rawStored = storage?.get ? storage.get(key) : null } catch { rawStored = null }
  const hadPlanEnabled = Boolean(rawStored && typeof rawStored === 'object' && typeof rawStored.planEnabled === 'boolean')
  const current = readWritingPreferences(storage, userId, { isPlan })
  const includePlanEnabled = hadPlanEnabled || isPlan || typeof patch.planEnabled === 'boolean'
  const next = {
    enabled: current.standardEnabled,
    ...(includePlanEnabled ? { planEnabled: current.planEnabled } : {}),
    localAuto: current.localAuto,
    learning: current.learning,
    hints: current.hints,
  }
  if (typeof patch.enabled === 'boolean') {
    if (isPlan) next.planEnabled = patch.enabled
    else next.enabled = patch.enabled
  }
  if (typeof patch.planEnabled === 'boolean') next.planEnabled = patch.planEnabled
  if (typeof patch.standardEnabled === 'boolean') next.enabled = patch.standardEnabled
  if (typeof patch.localAuto === 'boolean') next.localAuto = patch.localAuto
  if (typeof patch.learning === 'boolean') next.learning = patch.learning
  if (typeof patch.hints === 'boolean') next.hints = patch.hints

  storage.set(key, next)
  const resolvedPlanEnabled = typeof next.planEnabled === 'boolean' ? next.planEnabled : false
  return {
    enabled: isPlan ? resolvedPlanEnabled : next.enabled,
    standardEnabled: next.enabled,
    planEnabled: resolvedPlanEnabled,
    localAuto: next.localAuto,
    learning: next.learning,
    hints: next.hints,
  }
}
