// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Per-conversation AI account bindings (0.100.0 items 735 + 920).
// Pure module (zero Vue/uni imports) so node --test can verify cross-conversation and cross-matter isolation directly.

export const OFFICIAL_BINDING = 'official'

const statusOf = error => Number(error && (error.status || error.statusCode)) || 0

export function normalizeConversationBinding(provider) {
  if (provider === null || provider === OFFICIAL_BINDING) return OFFICIAL_BINDING
  const s = String(provider || '').trim()
  return s || undefined
}

export function createConversationOwnAiStore({ getBinding, setBinding, wrap = value => value } = {}) {
  const entries = wrap({})
  const generations = Object.create(null)

  function apply(conversationId, data) {
    if (!conversationId || !data) return
    const bound = Boolean(data.bound)
    const provider = bound ? (data.provider || null) : null
    entries[conversationId] = {
      loaded: true,
      bound,
      provider,
      effectiveProvider: data.effectiveProvider || null,
      inherited: !bound,
      problem: data.problem || '',
    }
  }

  return {
    entries,

    entryOf(conversationId) {
      return conversationId ? entries[conversationId] || null : null
    },

    /** Returns `undefined` when inherited/unloaded, `'official'` when bound to Official AI, or provider ID string. */
    overrideOf(conversationId) {
      const entry = conversationId ? entries[conversationId] : null
      if (!entry || !entry.bound) return undefined
      return entry.provider ? entry.provider : OFFICIAL_BINDING
    },

    problemOf(conversationId) {
      const entry = conversationId ? entries[conversationId] : null
      return entry && entry.problem ? entry.problem : ''
    },

    /** Seeds a locally chosen binding for a freshly created conversation before its first turn returns. */
    seed(conversationId, binding) {
      if (!conversationId) return
      const norm = normalizeConversationBinding(binding)
      if (!norm) return
      const isOfficial = norm === OFFICIAL_BINDING
      entries[conversationId] = {
        loaded: true,
        bound: true,
        provider: isOfficial ? null : norm,
        effectiveProvider: isOfficial ? null : norm,
        inherited: false,
        problem: '',
      }
    },

    clear(conversationId) {
      if (!conversationId) return
      delete entries[conversationId]
      delete generations[conversationId]
    },

    async load(conversationId) {
      if (!conversationId || typeof getBinding !== 'function') return null
      const gen = (generations[conversationId] || 0) + 1
      generations[conversationId] = gen
      try {
        const data = await getBinding(conversationId)
        if (generations[conversationId] !== gen) return entries[conversationId] || null
        if (data) apply(conversationId, data)
        return entries[conversationId] || null
      } catch (error) {
        if (generations[conversationId] !== gen) return entries[conversationId] || null
        // 403/404 in web or server mode: leave unset without clobbering any other conversation
        if ([403, 404].includes(statusOf(error))) return null
        return entries[conversationId] || null
      }
    },

    async pick(conversationId, provider) {
      if (!conversationId || typeof setBinding !== 'function') return false
      const gen = (generations[conversationId] || 0) + 1
      generations[conversationId] = gen
      const data = await setBinding(conversationId, provider || null)
      if (generations[conversationId] !== gen) return true
      if (data) apply(conversationId, data)
      return true
    },
  }
}
