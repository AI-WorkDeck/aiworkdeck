// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// X7 / spec X-S1: turn any failure into one catalogued, user-facing message.
//
// A lawyer must never see "HTTP 502", "Failed to fetch", "SSE Connection Failed: 500" or a
// Java exception. Every failure maps to an `errors.<key>` locale entry that says what happened
// and what to do; the raw text survives only as `detail` (the Details toggle, feedback reports
// and logs). Catalogue and wording: readiness/qa/X7-error-catalog/CATALOG.md.
//
// Pure module (no uni / vue imports) so node --test can run it.
import { isCreditsRequired } from './requireAccountCore.js'
import {
  OWN_AI_ERROR_KEYS,
  OWN_AI_ERROR_SPEC,
  ownAiProviderDisplayName,
  parseOwnAiError,
  redactOwnAiSecrets,
} from './ownAiAccounts.js'

export const ERROR_KEYS = Object.freeze([
  'offline', 'timeout', 'localServiceDown', 'signInRequired', 'sessionExpired', 'forbidden',
  'balanceLow', 'balanceLowTurn', 'balanceTooLowForRequest', 'platformCreditsUnavailable', 'rateLimited', 'modelUnavailable', 'modelKeyInvalid', 'streamInterrupted',
  'serverError', 'maintenance', 'maybeProcessed', 'requestOutcomeUncertain', 'conflict', 'fileTooLarge', 'fileUnreadable', 'notFound',
  'marketplaceUnavailable', 'pluginInstallFailed', 'accountReconnect', 'modelNotConfigured', 'localOnlyChat', 'unknown',
  ...OWN_AI_ERROR_KEYS,
])

// What the primary button does for each message. The component renders it; callers wire it.
const ACTION = {
  // dev-board#3009: the chat used notes for local AI only; sending it again to the same cloud model is refused again.
  localOnlyChat: '',
  // dev-board#3198: look first, then decide; no button that sends it again.
  maybeProcessed: '',
  offline: 'retry', timeout: 'retry', localServiceDown: 'retry', signInRequired: 'signIn',
  sessionExpired: 'signIn', modelKeyInvalid: 'signIn', rateLimited: 'retry', modelUnavailable: 'retry',
  streamInterrupted: 'retry', serverError: 'retry', maintenance: 'retry', requestOutcomeUncertain: 'retry', conflict: 'refresh', notFound: 'refresh',
  marketplaceUnavailable: 'refresh', pluginInstallFailed: 'retry', accountReconnect: 'reconnect', unknown: 'retry',
  // Q29: retrying with an empty wallet fails the same way; the button opens top-up instead.
  balanceLow: 'topUp',
  // N9 (rc-0.94.0): credit ran out after earlier steps of the turn had run (and were charged).
  balanceLowTurn: 'topUp',
  // 0.95.2: the wallet has money but not enough for this request's up-front reservation.
  balanceTooLowForRequest: 'topUp',
  // 0.95.2: the platform's own provider account is short; nothing for the user to top up.
  platformCreditsUnavailable: 'retry',
  // dev-board#2863 (INTERFACE.md §4): own AI account failures never open official Top Up.
  ...Object.fromEntries(Object.values(OWN_AI_ERROR_SPEC).map((s) => [s.key, s.action])),
  // dev-board#2611: the server has no model configured; retrying fails the same way, so no button.
  modelNotConfigured: '',
}

// Q21: account-class failures of the AI channel (the backend's AccountException kinds) that signing
// in again fixes: the stored key was rejected (UNAUTHORIZED) or the platform AI connection no longer
// matches this site (MALFORMED, e.g. 「平台 AI 通道配置与当前站点不符，请刷新账户连接」).
const RECONNECT_KINDS = new Set(['UNAUTHORIZED', 'MALFORMED'])

/** The words under errors.* where the brand sells no top-up: they send the user to the operator of the service. */
export const noTopUpKey = (key) => 'noTopUp.' + ({ balanceTooLowForRequest: key, balanceLowTurn: 'turnStopped' }[key] || 'creditsUsedUp')

const DETAIL_MAX = 300

function textOf(err) {
  if (err == null) return ''
  if (typeof err === 'string') return err
  const parts = []
  if (err.message) parts.push(String(err.message))
  // uni.request rejects with a bare { errMsg: 'request:fail …' } when the connection itself fails
  if (!err.message && typeof err.errMsg === 'string') parts.push(err.errMsg)
  if (err.data && typeof err.data === 'object' && err.data.message && err.data.message !== err.message) parts.push(String(err.data.message))
  return parts.join(' — ')
}

function statusOf(err, text) {
  const direct = Number(err && (err.status || err.statusCode || (err.response && err.response.status)))
  if (Number.isInteger(direct) && direct >= 100) return direct
  const m = /\b(?:HTTP|status|SSE Connection Failed:?|failed:?)\s*(\d{3})\b/i.exec(text)
  return m ? Number(m[1]) : 0
}

function codeOf(err) {
  const c = err && (err.code ?? (err.data && err.data.code))
  const n = Number(c)
  return Number.isFinite(n) ? n : String(c || '')
}

const NETWORK = /failed to fetch|networkerror|network request failed|net::err_|econnrefused|econnreset|load failed|网络错误|network error|request:fail(?! timeout)/i
const TIMEOUT = /time(?:d)?[ -]?out|timeout|超时/i
const MODEL_UNAVAILABLE = /model[^.]{0,40}(not found|unavailable|does not exist|no such)|模型[^。]{0,12}(不可用|不存在)|AI_MODEL_UNAVAILABLE/i
const KEY_INVALID = /(invalid|incorrect|bad)[ _-]?api[ _-]?key|api key[^.]{0,20}(invalid|rejected)|AI_KEY_INVALID/i
const UNREADABLE = /encrypted|password[- ]protected|corrupt|cannot (open|parse)|unreadable|DOC_REJECTED|DOC_ENCRYPTED|损坏|无法解析/i
const MARKETPLACE = /registry|marketplace|插件市场|unable to tunnel/i

/**
 * @param {unknown} err  Error / fetch failure / backend envelope / string
 * @param {object} [ctx]
 * @param {string} [ctx.fallbackKey='unknown']  key when nothing matches (must be in ERROR_KEYS)
 * @param {boolean} [ctx.partial]   a streamed answer was already partly shown
 * @param {boolean} [ctx.desktop]   running in the desktop app (fetch failures mean the local service)
 * @param {'marketplace'|'pluginInstall'} [ctx.area]  narrows generic failures to an area message
 * @param {object} [ctx.params]     interpolation params (e.g. {name}, {limit})
 * @param {string} [ctx.accountKind] AccountException kind from an account-class error payload
 * @returns {{ key: string, params: object, action: string, detail: string }}
 */
export function toUserMessage(err, ctx = {}) {
  // dev-board#2320: the backend already chose the notice it saves in history; show that one
  const raw = textOf(err)

  // dev-board#2863 (INTERFACE.md §4): match AI_OWN_ACCOUNT FIRST — before official balanceLow,
  // 402/429, or AI_NOTICE — so own-account failures never send the user to official Top Up.
  const ownAi = parseOwnAiError(raw)
  if (ownAi) {
    const providerName = ownAiProviderDisplayName(ownAi.provider, ctx.translate)
    return {
      key: ownAi.key,
      params: { ...(ctx.params || {}), provider: providerName },
      action: ownAi.action,
      secondaryAction: ownAi.secondaryAction || '',
      provider: ownAi.provider,
      reason: ownAi.reason,
      detail: redactOwnAiSecrets(ownAi.readable).slice(0, DETAIL_MAX),
    }
  }

  const chosen = (/ \[AI_NOTICE:(\w+)\]/.exec(raw) || [])[1]
  const text = raw.replace(/ \[AI_NOTICE:\w+\]/, '')
  const status = statusOf(err, text)
  const code = codeOf(err)
  const name = String((err && err.name) || '')
  const statusLabel = status && !text.includes('HTTP ' + status) ? 'HTTP ' + status : ''
  const detail = redactOwnAiSecrets([statusLabel, text].filter(Boolean).join(' · ')).slice(0, DETAIL_MAX)
  const done = (key) => ({ key, params: { ...(ctx.params || {}) }, action: key in ACTION ? ACTION[key] : 'retry', detail })
  const fallback = ERROR_KEYS.includes(ctx.fallbackKey) ? ctx.fallbackKey : 'unknown'

  // dev-board#3198: a server under maintenance is neither an expired sign-in nor "something went wrong".
  // The sentence has no time: it stays in the conversation, the status bar has the current estimate.
  if (err && (err.maintenance || err.reason === 'maintenance')) return done('maintenance')
  if (err && (err.maybeProcessed || err.reason === 'maybe_processed')) return done('maybeProcessed')
  // Account and billing first: they carry their own codes regardless of HTTP status.
  if (RECONNECT_KINDS.has(String(ctx.accountKind || (err && err.kind) || ''))) return done('accountReconnect')
  if (chosen && (!ctx.partial || chosen === 'localOnlyChat' || chosen === 'maybeProcessed' || chosen === 'requestOutcomeUncertain') && ERROR_KEYS.includes(chosen)) return done(chosen)
  if ((err && err.accountRequired === true) || code === 4011) return done('signInRequired')
  if (code === 4010) return done('sessionExpired')
  // D39: the chat-start refusal carries the account envelope (reason=no_credits); match it before any text
  if (isCreditsRequired(err)) return done('balanceLow')
  if (status === 402 || code === 4020 || /AI_QUOTA_EXHAUSTED|insufficient (balance|credit)|credit has run out|balance is insufficient|no credits balance|balance has run out|余额不足|余额为空|余额已用完|额度不足|额度已用完/i.test(text)) return done('balanceLow')
  if (status === 429 || code === 4290 || /rate.?limit|too many requests|限流/i.test(text)) return done('rateLimited')
  if (KEY_INVALID.test(text)) return done('modelKeyInvalid')
  if (MODEL_UNAVAILABLE.test(text)) return done('modelUnavailable')

  // A stream that broke after part of the answer arrived: keep the part, offer Retry.
  if (ctx.partial && (NETWORK.test(text) || /SSE|stream|terminated|aborted by peer/i.test(text) || status >= 500)) return done('streamInterrupted')

  if (status === 401) return done('signInRequired')
  if (status === 403) return done('forbidden')
  if (status === 404) return done(ctx.area === 'marketplace' ? 'marketplaceUnavailable' : 'notFound')
  if (status === 409 || code === 4090) return done('conflict')
  if (status === 413) return done('fileTooLarge')
  if (status === 504 || name === 'TimeoutError' || (name !== 'AbortError' && TIMEOUT.test(text))) return done('timeout')

  if (ctx.area === 'marketplace' && (NETWORK.test(text) || MARKETPLACE.test(text) || status >= 500)) return done('marketplaceUnavailable')
  if (ctx.area === 'pluginInstall') return done('pluginInstallFailed')
  if (UNREADABLE.test(text)) return done('fileUnreadable')

  if (name === 'TypeError' && NETWORK.test(text) || NETWORK.test(text)) {
    const offline = typeof navigator !== 'undefined' && navigator && navigator.onLine === false
    return done(ctx.desktop && !offline ? 'localServiceDown' : 'offline')
  }
  if (status >= 500) return done('serverError')
  return done(fallback)
}

/** Text guaranteed to be safe to show: no raw status lines or exception names. */
export function isRawTechnicalText(s) {
  return /\bHTTP \d{3}\b|Failed to fetch|SSE Connection|Exception|\bError:/.test(String(s || ''))
}

// Failure kinds worth stating in catalogue words even where the caller has its own wording:
// the user needs to act on these (sign in, reconnect, wait, top up), not just "X failed".
const ACTIONABLE = new Set(['offline', 'timeout', 'localServiceDown', 'signInRequired', 'sessionExpired',
  'forbidden', 'balanceLow', 'rateLimited', 'conflict', 'fileTooLarge', 'modelKeyInvalid', 'maybeProcessed'])

// Text that must never reach a lawyer: transport/JS/Java internals, raw payloads.
// request:fail is uni.request's raw transport text (C32 retest: it reached a toast verbatim)
const TECHNICAL = /request:fail|Failed to fetch|NetworkError|net::|ECONN|ETIMEDOUT|Cannot read propert|is not (?:a function|defined)|\bundefined\b|\bnull\b|\[object |status code|\bSSE\b|Stream Error|Broken pipe|Connection reset|\bat [\w.$]+ \(|^[A-Z][A-Za-z]+(?:Error|Exception)\b|^\s*[{[]|<\/?[a-z]/

function isTechnical(msg) {
  return !msg || msg.length > 200 || isRawTechnicalText(msg) || TECHNICAL.test(msg)
}

/**
 * X-S1 part 3: the text for a failure toast. Never raw transport/JS text.
 *  1. a structurally classified failure (HTTP status, account/rate/conflict code, fetch/timeout error)
 *     or one whose text is technical, and of an actionable kind → the catalogue message;
 *  2. otherwise a readable message — a localized backend business error, or our own translated
 *     error thrown by the component — is shown as is;
 *  3. otherwise the caller's context-specific fallback ("Install failed"), else the catalogue.
 * @param {unknown} err
 * @param {string} fallbackText already-translated, context-specific text (may be '')
 * @param {(key: string, params?: object) => string} translate
 * @param {object} [ctx] toUserMessage context; `fixed: true` = the caller's own sentence for every other
 *   failure, only a server under maintenance and a lost answer replace it (dev-board#3198)
 */
export function errorTextFor(err, fallbackText, translate, ctx = {}) {
  // the sentence with the expected time, or "may already have been processed" (dev-board#3198)
  if (err?.name === 'MaintenanceError') return err.message
  if (err?.name === 'MaybeProcessedError') return isTechnical(err.message) ? translate('errors.maybeProcessed') : err.message
  if (ctx.fixed) return fallbackText
  const m = toUserMessage(err, ctx)
  const msg = typeof err === 'string' ? err.trim() : (err && typeof err.message === 'string' ? err.message.trim() : '')
  const o = err && typeof err === 'object' ? err : {}
  const structured = o.accountRequired === true || Number(o.status) >= 400
    || [4010, 4011, 4020, 4090, 4290].includes(Number(o.code))
    || ['TypeError', 'TimeoutError'].includes(o.name)
  if ((structured || isTechnical(msg)) && ACTIONABLE.has(m.key)) return translate('errors.' + m.key, m.params)
  if (!isTechnical(msg)) return msg
  return fallbackText || translate('errors.' + m.key, m.params)
}
