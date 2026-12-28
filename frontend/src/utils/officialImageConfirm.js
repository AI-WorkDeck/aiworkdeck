// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Pure helpers for the one-time Official AI image confirmation flow (dev-board#2863, INTERFACE.md §7).
// Zero Vue/uni dependencies so node --test can run it directly.

export const OFFICIAL_IMAGE_CONFIRM_KIND = 'official_image'

/** True when a question or confirmKind string represents the §7 official_image confirmation card. */
export function isOfficialImageCard(questionOrKind) {
  if (typeof questionOrKind === 'string') {
    return questionOrKind.trim() === OFFICIAL_IMAGE_CONFIRM_KIND
  }
  return Boolean(questionOrKind && questionOrKind.confirmKind === OFFICIAL_IMAGE_CONFIRM_KIND)
}

/**
 * True when the user selected option #2 ("换账户 / Switch account") on an `official_image` card
 * (INTERFACE.md §7.2 & §7.3). Matches by index 1 of `targetQuestion.options` so all 20 locales work
 * reliably, with a localized-label fallback if the question object is unavailable.
 */
export function isSwitchAccountChoice(option, targetQuestion, tr) {
  const isOfficial = isOfficialImageCard(option && option.confirmKind) || isOfficialImageCard(targetQuestion)
  if (!isOfficial) return false
  const selected = Array.isArray(option && option.selected) ? option.selected : []
  if (selected.length !== 1) return false
  const picked = String(selected[0] || '').trim()
  if (!picked) return false
  if (targetQuestion && Array.isArray(targetQuestion.options) && targetQuestion.options.length >= 2) {
    return picked === String(targetQuestion.options[1] || '').trim()
  }
  const localizedSwitch = typeof tr === 'function' ? String(tr('chat.officialImageSwitchLabel') || '').trim() : ''
  const localizedErrAction = typeof tr === 'function' ? String(tr('errors.actions.switchAccount') || '').trim() : ''
  return picked === '换账户'
    || picked === 'Switch account'
    || (localizedSwitch && picked === localizedSwitch)
    || (localizedErrAction && picked === localizedErrAction)
}

/**
 * Extract `{ officialPermit, provider }` when `POST /api/agent/ppt/retry-missing` returns HTTP 409
 * `{ reason: 'official_image_required', officialPermit, provider }` (INTERFACE.md §7.4).
 */
export function extractOfficialImageRetryRequired(err) {
  if (!err || typeof err !== 'object') return null
  const status = Number(err.status || err.statusCode || 0)
  const reason = err.reason || (err.data && err.data.reason) || ''
  if (status !== 409 || reason !== 'official_image_required') return null
  const officialPermit = String(err.officialPermit || (err.data && err.data.officialPermit) || '').trim()
  if (!officialPermit) return null
  const provider = String(err.provider || (err.data && err.data.provider) || '').trim()
  return { officialPermit, provider }
}

/**
 * True when `POST /api/agent/ppt/generate` or `POST /api/agent/ppt/retry-missing` rejected a permit
 * with `reason: 'official_permit_invalid'` (INTERFACE.md §7.4).
 */
export function isOfficialPermitInvalid(err) {
  if (!err || typeof err !== 'object') return false
  const reason = err.reason || (err.data && err.data.reason) || ''
  return reason === 'official_permit_invalid'
}
