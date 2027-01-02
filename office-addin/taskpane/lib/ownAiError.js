// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Own AI account & plan stream/send error parser for Office Add-in (dev-board#2863, INTERFACE.md §4, INTERFACE-PLANS.md §4).
// Matches `AI_OWN_ACCOUNT:<provider>:<reason>[@<unixSec>]` FIRST, before official quota/credits handlers,
// so own-account and subscription-plan failures never display an official Top Up button or raw error codes.

const OWN_AI_ERROR_RE = /AI_OWN_ACCOUNT:([a-z0-9_-]+):([a-z0-9_]+)(?:@(\d+))?/i

const FIXED_PROVIDER_NAMES = Object.freeze({
  deepseek: 'DeepSeek',
  claude: 'Claude',
  openai: 'OpenAI',
  openrouter: 'OpenRouter',
})

const PLAN_PROGRAM_META = Object.freeze({
  'chatgpt-plan': Object.freeze({ program: 'Codex', installUrl: 'https://developers.openai.com/codex/cli' }),
  'claude-plan': Object.freeze({ program: 'Claude Code', installUrl: 'https://code.claude.com/docs/en/setup' }),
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
  signed_out: 'ownAiPlanSignedOut',
  usage_limit: 'ownAiPlanUsageLimit',
  not_installed: 'ownAiPlanNotInstalled',
  outdated: 'ownAiPlanOutdated',
  broken: 'ownAiPlanBroken',
  other: 'ownAiOther',
})

// The backend names `ollama` only when an address on this computer cannot be reached.
const OLLAMA_UNREACHABLE_KEY = 'ownAiOllamaUnreachable'

export const OWN_AI_ADDIN_ERROR_KEYS = Object.freeze([
  ...Object.values(REASON_TO_KEY),
  'ownAiPlanUsageLimitUntil',
  OLLAMA_UNREACHABLE_KEY,
])

export function formatPlanResetTime(unixSeconds, locale = undefined) {
  const sec = Number(unixSeconds)
  if (!Number.isFinite(sec) || sec <= 0) return ''
  const date = new Date(sec * 1000)
  if (Number.isNaN(date.getTime())) return ''
  try {
    return new Intl.DateTimeFormat(locale || undefined, {
      month: 'numeric',
      day: 'numeric',
      hour: '2-digit',
      minute: '2-digit',
    }).format(date)
  } catch {
    return date.toISOString().slice(0, 16).replace('T', ' ')
  }
}

export function parseOwnAiError(rawText) {
  const s = String(rawText ?? '')
  const match = OWN_AI_ERROR_RE.exec(s)
  if (!match) return null
  const provider = match[1].toLowerCase()
  const reason = match[2].toLowerCase()
  const resetAtUnix = match[3] ? Number(match[3]) : 0
  const baseKey = provider === 'ollama' && reason === 'unreachable'
    ? OLLAMA_UNREACHABLE_KEY
    : REASON_TO_KEY[reason] || REASON_TO_KEY.other
  const key = reason === 'usage_limit' && resetAtUnix > 0 ? 'ownAiPlanUsageLimitUntil' : baseKey
  const meta = PLAN_PROGRAM_META[provider] || null
  const out = { provider, reason, key }
  if (resetAtUnix > 0) out.resetAtUnix = resetAtUnix
  if (meta) {
    out.program = meta.program
    out.installUrl = meta.installUrl
  }
  return out
}

export function ownAiProviderDisplayName(provider, tr) {
  const p = String(provider || '').toLowerCase()
  if (p === 'chatgpt-plan') return typeof tr === 'function' ? tr('ownAiProviderChatgptPlan') : 'ChatGPT Plan'
  if (p === 'claude-plan') return typeof tr === 'function' ? tr('ownAiProviderClaudePlan') : 'Claude Plan'
  if (FIXED_PROVIDER_NAMES[p]) return FIXED_PROVIDER_NAMES[p]
  if (p === 'custom') return typeof tr === 'function' ? tr('ownAiProviderCustom') : 'Custom service'
  if (p === 'ollama') return typeof tr === 'function' ? tr('ownAiProviderOllama') : 'Local Ollama'
  return provider ? String(provider) : (typeof tr === 'function' ? tr('ownAiProviderGeneric') : 'AI')
}

/**
 * If `rawText` contains an `AI_OWN_ACCOUNT:<provider>:<reason>[@<unixSec>]` marker, return a plain-language
 * localized explanation matching desktop chat; otherwise return `null`.
 */
export function formatOwnAiError(rawText, tr, locale = undefined) {
  const parsed = parseOwnAiError(rawText)
  if (!parsed) return null
  const providerName = ownAiProviderDisplayName(parsed.provider, tr)
  const resetAt = parsed.resetAtUnix ? formatPlanResetTime(parsed.resetAtUnix, locale) : ''
  const params = {
    provider: providerName,
    ...(parsed.program ? { program: parsed.program } : {}),
    ...(parsed.installUrl ? { installUrl: parsed.installUrl } : {}),
    ...(resetAt ? { resetAt } : {}),
  }
  if (typeof tr === 'function') {
    return tr(parsed.key, params)
  }
  return `${providerName}: ${parsed.key}`
}
