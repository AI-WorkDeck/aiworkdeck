// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
//
// Portions adapted from Orca (https://github.com/stablyai/orca, commit
// a976dd5a0f49b003dd15ee8c0f565bb45d609e12), MIT License:
//   src/renderer/src/components/settings/accounts/account-directory.tsx
//   src/renderer/src/components/settings/accounts/account-provider.tsx
//   src/renderer/src/components/settings/accounts/account-card.tsx
//   src/renderer/src/components/settings/accounts/usage/DeepSeekApiKeyField.tsx
//   src/shared/agent-session/failures/agent-session-failure-copy.ts
//
// Pure logic for the user's own AI accounts (dev-board#2863, INTERFACE.md §§1–4).
// Zero Vue/uni dependencies so node --test can run it directly.

export const OWN_AI_PROVIDERS = Object.freeze(['deepseek', 'claude', 'openai', 'openrouter', 'custom'])
export const OFFICIAL_PROVIDER = null
export const DEFAULT_OLLAMA_BASE_URL = 'http://127.0.0.1:11434/v1'

const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '[::1]', '::1'])
const PRINTABLE_ASCII_KEY_RE = /^[\x21-\x7e]+$/
const MAX_KEY_LENGTH = 2048

// Providers that do not serve Mainland China / HK / Macau (PLAN.md §3, EVIDENCE.md §3).
export const REGION_RESTRICTED_PROVIDERS = new Set(['claude', 'openai'])

/**
 * Canonical provider display names (proper nouns stay in original script;
 * `custom` and `official` are translated via i18n keys).
 */
export const PROVIDER_FIXED_NAMES = Object.freeze({
  deepseek: 'DeepSeek',
  claude: 'Claude',
  openai: 'OpenAI',
  openrouter: 'OpenRouter',
})

/** True when `raw` is a clean loopback URL (http or https, matching desktop/main/own-ai/accounts.js). */
export function isLoopbackBaseUrl(raw) {
  const s = String(raw ?? '').trim()
  if (!s) return false
  let url
  try {
    url = new URL(s)
  } catch (_) {
    return false
  }
  return (url.protocol === 'http:' || url.protocol === 'https:')
    && LOOPBACK_HOSTS.has(url.hostname.toLowerCase())
    && !url.username && !url.password && !url.search && !url.hash
}

/**
 * Validate and normalize a custom provider base URL (matches desktop/main/own-ai/accounts.js):
 * accepts https:// or loopback http:// (localhost, 127.0.0.1, [::1]), without credentials, query, or hash.
 */
export function normalizeBaseUrl(raw) {
  const s = String(raw ?? '').trim()
  if (!s) return null
  let url
  try {
    url = new URL(s)
  } catch (_) {
    return null
  }
  const secure = url.protocol === 'https:'
    || (url.protocol === 'http:' && LOOPBACK_HOSTS.has(url.hostname.toLowerCase()))
  if (!secure || url.username || url.password || url.search || url.hash) return null
  return url.href.replace(/\/+$/, '')
}

/**
 * Ollama's OpenAI-compatible API is under /v1: add it to a normalized local address that has no path. Without
 * `anyPort` only Ollama's own port counts, because the address alone does not say which service it belongs to
 * (same rule: OwnAiProvider.completeOllamaBaseUrl in the backend). Every other address is returned unchanged.
 */
export function completeOllamaBaseUrl(baseUrl, { anyPort = false } = {}) {
  if (!isLoopbackBaseUrl(baseUrl)) return baseUrl
  const url = new URL(baseUrl)
  return url.pathname === '/' && (anyPort || url.port === '11434') ? `${url.origin}/v1` : baseUrl
}

/** True when a non-empty API key is valid printable ASCII on a single line. */
export function isValidApiKey(raw) {
  const key = String(raw ?? '').trim()
  return key.length > 0 && key.length <= MAX_KEY_LENGTH && PRINTABLE_ASCII_KEY_RE.test(key)
}

/**
 * Validate an add/replace form before calling host.ownAi.save / saveOwnAiModels.
 * Returns `{ ok: true, apiKey, baseUrl?, model?, auxModel?, keyUnchanged? }` or `{ ok: false, errorKey }`.
 * `options.ollama`: the form is on the local Ollama tab. Never puts the entered key into any error field.
 */
export function validateOwnAiDraft(provider, draft = {}, options = {}) {
  if (!OWN_AI_PROVIDERS.includes(provider)) {
    return { ok: false, errorKey: 'admin.ownAi.errUnknownProvider' }
  }
  const apiKey = String(draft.apiKey ?? '').trim()
  if (provider !== 'custom') {
    if (!apiKey) return { ok: false, errorKey: 'admin.ownAi.errKeyRequired' }
    if (!isValidApiKey(apiKey)) return { ok: false, errorKey: 'admin.ownAi.errInvalidKey' }
    return { ok: true, apiKey }
  }

  const entered = normalizeBaseUrl(draft.baseUrl)
  if (!entered) return { ok: false, errorKey: 'admin.ownAi.errInvalidUrl' }
  const existingNorm = completeOllamaBaseUrl(normalizeBaseUrl(options.existingBaseUrl))
  const baseUrl = completeOllamaBaseUrl(entered, { anyPort: Boolean(options.ollama) })
  const loopback = isLoopbackBaseUrl(baseUrl)
  const keyUnchanged = Boolean(
    options.existingSaved
    && !options.hasProblem
    && existingNorm
    && existingNorm === baseUrl
    && !apiKey
  )
  if (!loopback && !apiKey && !keyUnchanged) {
    return { ok: false, errorKey: 'admin.ownAi.errKeyRequired' }
  }
  if (apiKey && !isValidApiKey(apiKey)) {
    return { ok: false, errorKey: 'admin.ownAi.errInvalidKey' }
  }
  const model = String(draft.model ?? '').trim()
  if (!model) return { ok: false, errorKey: 'admin.ownAi.errModelRequired' }
  const auxModel = String(draft.auxModel ?? '').trim()
  return { ok: true, apiKey, baseUrl, model, auxModel, askOnly: loopback, keyUnchanged }
}

/** Map desktop IPC `code` or `problem` (INTERFACE.md §1) to a localized i18n key. */
export function desktopCodeToErrorKey(code) {
  const map = {
    'invalid-key': 'admin.ownAi.errInvalidKey',
    'invalid-url': 'admin.ownAi.errInvalidUrl',
    'unknown-provider': 'admin.ownAi.errUnknownProvider',
    'encryption-unavailable': 'admin.ownAi.errEncryptionUnavailable',
    'undecryptable': 'admin.ownAi.errUndecryptable',
    'unreadable': 'admin.ownAi.errUnreadable',
    'denied': 'admin.ownAi.errDenied',
    'write-failed': 'admin.ownAi.errWriteFailed',
  }
  return map[String(code || '')] || 'admin.ownAi.errWriteFailed'
}

/** Map backend PUT `reason` (INTERFACE.md §2) to a localized i18n key. */
export function backendReasonToErrorKey(reason) {
  const map = {
    unknown_provider: 'admin.ownAi.errUnknownProvider',
    no_key: 'admin.ownAi.errNoKey',
    not_ready: 'admin.ownAi.errNotReady',
    invalid_model: 'admin.ownAi.errInvalidModel',
    model_required: 'admin.ownAi.errModelRequired',
  }
  return map[String(reason || '')] || 'admin.ownAi.errSwitchFailed'
}

/**
 * Merge desktop credential status (`host.ownAi.status()`) and backend account metadata
 * (`GET /api/ai/own-account`) into ordered display rows (Official AI + 5 own providers).
 * Keys never appear here — only booleans and non-secret metadata.
 * When `activeKnown` is false (backend state could not be read), or the active account is one this
 * version does not know, no row is marked active: it must never look like Official AI.
 */
export function buildOwnAiRows({ desktopAccounts = {}, backendAccounts = {}, activeProvider = null, ready = true, activeKnown = true } = {}) {
  const active = (activeKnown && activeProvider) || null
  const officialRow = {
    id: 'official',
    provider: null,
    isOfficial: true,
    saved: true,
    active: activeKnown && active === null,
    canSwitch: !activeKnown || active !== null,
    problem: '',
    baseUrl: '',
    askOnly: false,
    regionRestricted: false,
    model: '',
    auxModel: '',
    models: [],
  }

  const ownRows = OWN_AI_PROVIDERS.map((provider) => {
    const desk = (desktopAccounts && desktopAccounts[provider]) || {}
    const back = (backendAccounts && backendAccounts[provider]) || {}
    const saved = Boolean(desk.saved)
    const problem = saved && desk.problem ? String(desk.problem) : ''
    const baseUrl = provider === 'custom' ? String(desk.baseUrl || '') : ''
    const askOnly = provider === 'custom'
      ? (typeof back.askOnly === 'boolean' ? back.askOnly : isLoopbackBaseUrl(baseUrl))
      : false
    const isActive = activeKnown && active === provider
    return {
      id: provider,
      provider,
      isOfficial: false,
      saved,
      active: isActive,
      canSwitch: activeKnown && saved && !problem && !isActive && ready,
      problem,
      baseUrl,
      askOnly,
      regionRestricted: REGION_RESTRICTED_PROVIDERS.has(provider),
      model: String(back.model || ''),
      auxModel: String(back.auxModel || ''),
      models: Array.isArray(back.models) ? back.models : [],
    }
  })

  return [officialRow, ...ownRows]
}

/**
 * Candidate switch targets when removing the currently active account (INTERFACE.md §2 rule #2):
 * Official AI is always available, plus any other saved, readable provider (excluding custom
 * without a configured model name so switching cannot fail with `model_required`).
 */
export function removalReplacementTargets({ desktopAccounts = {}, backendAccounts = {}, removingProvider }) {
  const targets = [{ provider: null, id: 'official' }]
  for (const provider of OWN_AI_PROVIDERS) {
    if (provider === removingProvider) continue
    const desk = (desktopAccounts && desktopAccounts[provider]) || {}
    if (!desk.saved || desk.problem) continue
    if (provider === 'custom') {
      const model = backendAccounts && backendAccounts.custom ? String(backendAccounts.custom.model || '').trim() : ''
      if (!model) continue
    }
    targets.push({ provider, id: provider })
  }
  return targets
}

/**
 * Redact anything that looks like an API key or bearer token before putting text into
 * error details or diagnostic strings (defense in depth — secrets must never surface).
 */
export function redactOwnAiSecrets(text) {
  if (!text) return ''
  return String(text)
    .replace(/\b(Bearer\s+)[^\s,;'"`]+/gi, '$1[redacted]')
    .replace(/\b(sk-(?:ant-|or-v1-|proj-)?[A-Za-z0-9_-]{8,})\b/g, '[redacted]')
    .replace(/\b(awdk_[A-Za-z0-9_-]{6,})\b/g, '[redacted]')
}

// INTERFACE.md §4: chat stream error wire format:
//   Stream Error: AI_OWN_ACCOUNT:<provider>:<reason>: <可读句> [AI_NOTICE:…]
const OWN_AI_ERROR_RE = /AI_OWN_ACCOUNT:([a-z0-9_-]+):([a-z0-9_]+)(?::\s*([\s\S]*))?/i

/**
 * Mapping from backend `AI_OWN_ACCOUNT:<provider>:<reason>` to catalogue key & button pair
 * (INTERFACE.md §4). Never falls back to official Top-Up or auto-switches accounts.
 */
export const OWN_AI_ERROR_SPEC = Object.freeze({
  no_key: { key: 'ownAiNoKey', action: 'openAiSettings', secondaryAction: 'switchAccount' },
  not_ready: { key: 'ownAiNotReady', action: 'retry', secondaryAction: 'openAiSettings' },
  invalid_key: { key: 'ownAiKeyInvalid', action: 'openAiSettings', secondaryAction: 'switchAccount' },
  no_access: { key: 'ownAiNoAccess', action: 'openAiSettings', secondaryAction: 'switchAccount' },
  region: { key: 'ownAiRegionBlocked', action: 'openAiSettings', secondaryAction: 'switchAccount' },
  no_balance: { key: 'ownAiBalanceLow', action: 'retry', secondaryAction: 'switchAccount' },
  rate_limited: { key: 'ownAiRateLimited', action: 'retry', secondaryAction: 'switchAccount' },
  busy: { key: 'ownAiBusy', action: 'retry', secondaryAction: 'switchAccount' },
  unreachable: { key: 'ownAiNetworkError', action: 'retry', secondaryAction: 'switchAccount' },
  context: { key: 'ownAiContextTooLong', action: 'switchModel', secondaryAction: '' },
  model_unavailable: { key: 'ownAiModelUnavailable', action: 'switchModel', secondaryAction: '' },
  refused: { key: 'ownAiRefused', action: 'retry', secondaryAction: 'switchAccount' },
  other: { key: 'ownAiOther', action: 'retry', secondaryAction: 'switchAccount' },
})

// The backend names `ollama` only when an address on this computer cannot be reached.
const OLLAMA_UNREACHABLE_KEY = 'ownAiOllamaUnreachable'

export const OWN_AI_ERROR_KEYS = Object.freeze(
  [...Object.values(OWN_AI_ERROR_SPEC).map((entry) => entry.key), OLLAMA_UNREACHABLE_KEY]
)

/**
 * Parse a `Stream Error: AI_OWN_ACCOUNT:<provider>:<reason>: <readable>` string.
 * Returns null if the message does not carry the `AI_OWN_ACCOUNT:` marker.
 */
export function parseOwnAiError(rawText) {
  const s = String(rawText ?? '')
  const match = OWN_AI_ERROR_RE.exec(s)
  if (!match) return null
  const provider = match[1].toLowerCase()
  const reason = match[2].toLowerCase()
  const readable = (match[3] || '').replace(/\s*\[AI_NOTICE:\w+\]\s*$/i, '').trim()
  const spec = OWN_AI_ERROR_SPEC[reason] || OWN_AI_ERROR_SPEC.other
  return {
    provider,
    reason,
    key: provider === 'ollama' && reason === 'unreachable' ? OLLAMA_UNREACHABLE_KEY : spec.key,
    action: spec.action,
    secondaryAction: spec.secondaryAction,
    readable: redactOwnAiSecrets(readable),
  }
}

/** Resolve a human-readable provider name using optional translator `tr`. */
export function ownAiProviderDisplayName(provider, tr) {
  const p = String(provider || '').toLowerCase()
  if (PROVIDER_FIXED_NAMES[p]) return PROVIDER_FIXED_NAMES[p]
  if (p === 'custom') return typeof tr === 'function' ? tr('admin.ownAi.providerCustomShort') : 'Custom service'
  if (p === 'ollama') return typeof tr === 'function' ? tr('admin.ownAi.providerOllamaName') : 'Ollama'
  return provider ? String(provider) : (typeof tr === 'function' ? tr('admin.ownAi.providerGeneric') : 'AI')
}
