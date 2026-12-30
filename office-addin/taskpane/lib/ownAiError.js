// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Own AI account stream/send error parser for Office Add-in (dev-board#2863, INTERFACE.md §4).
// Matches `AI_OWN_ACCOUNT:<provider>:<reason>` FIRST, before official quota/credits handlers,
// so own-account failures never display an official Top Up button or raw error codes.

const OWN_AI_ERROR_RE = /AI_OWN_ACCOUNT:([a-z0-9_-]+):([a-z0-9_]+)/i

const FIXED_PROVIDER_NAMES = Object.freeze({
  deepseek: 'DeepSeek',
  claude: 'Claude',
  openai: 'OpenAI',
  openrouter: 'OpenRouter',
})

const REASON_TO_KEY = Object.freeze({
  no_key: 'ownAiNoKey',
  not_ready: 'ownAiNotReady',
  invalid_key: 'ownAiKeyInvalid',
  no_access: 'ownAiNoAccess',
  region: 'ownAiRegionBlocked',
  no_balance: 'ownAiBalanceLow',
  rate_limited: 'ownAiRateLimited',
  busy: 'ownAiBusy',
  unreachable: 'ownAiNetworkError',
  context: 'ownAiContextTooLong',
  model_unavailable: 'ownAiModelUnavailable',
  refused: 'ownAiRefused',
  other: 'ownAiOther',
})

// The backend names `ollama` only when an address on this computer cannot be reached.
const OLLAMA_UNREACHABLE_KEY = 'ownAiOllamaUnreachable'

export const OWN_AI_ADDIN_ERROR_KEYS = Object.freeze([...Object.values(REASON_TO_KEY), OLLAMA_UNREACHABLE_KEY])

export function parseOwnAiError(rawText) {
  const s = String(rawText ?? '')
  const match = OWN_AI_ERROR_RE.exec(s)
  if (!match) return null
  const provider = match[1].toLowerCase()
  const reason = match[2].toLowerCase()
  const key = provider === 'ollama' && reason === 'unreachable'
    ? OLLAMA_UNREACHABLE_KEY
    : REASON_TO_KEY[reason] || REASON_TO_KEY.other
  return { provider, reason, key }
}

export function ownAiProviderDisplayName(provider, tr) {
  const p = String(provider || '').toLowerCase()
  if (FIXED_PROVIDER_NAMES[p]) return FIXED_PROVIDER_NAMES[p]
  if (p === 'custom') return typeof tr === 'function' ? tr('ownAiProviderCustom') : 'Custom service'
  if (p === 'ollama') return typeof tr === 'function' ? tr('ownAiProviderOllama') : 'Local Ollama'
  return provider ? String(provider) : (typeof tr === 'function' ? tr('ownAiProviderGeneric') : 'AI')
}

/**
 * If `rawText` contains an `AI_OWN_ACCOUNT:<provider>:<reason>` marker, return a plain-language
 * localized explanation matching desktop chat; otherwise return `null`.
 */
export function formatOwnAiError(rawText, tr) {
  const parsed = parseOwnAiError(rawText)
  if (!parsed) return null
  const providerName = ownAiProviderDisplayName(parsed.provider, tr)
  if (typeof tr === 'function') {
    return tr(parsed.key, { provider: providerName })
  }
  return `${providerName}: ${parsed.key}`
}
