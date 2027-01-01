// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// One message when an edit did not apply (V01): a title that says so, then why and what to do.
// Every path uses it: typing and paste refusals, the Word / Excel / PPT toolbar, and AI edits.

// Only part of the edit may be in the document: the title must not say that nothing was applied.
const PARTIAL = new Set(['SHEET_WRITE_PARTIAL', 'SHEET_CHART_PARTIAL', 'TABLE_CHANGE_PARTIAL'])
const CJK = /[㐀-鿿]/

// Worker messages without a code are in Chinese or English: show one only in its own language.
function isUiLanguage(raw, locale) {
  return !!raw && (/^zh/i.test(locale) ? CJK.test(raw) : /^en/i.test(locale) && !CJK.test(raw))
}

// A worker reply's own text for a message the UI shows, or `fallback` when that text is not in the UI language.
export function workerText(result, fallback, locale = '') {
  const raw = String(result?.message || result?.error || '')
  return isUiLanguage(raw, locale) ? raw : fallback
}

/**
 * @param result  the worker's failed reply ({ code | errorCode | error, message }), or null when there was none
 *                `localReason`: a reason already in the UI language, used when the code has no text of its own
 * @param opts    { source: 'user' | 'ai', sure: false when the edit may have landed (cut-off text);
 *                a relay timeout says so itself with `outcomeUnknown` }
 * @param i18n    { t, te, locale }
 * @returns {{ title: string, reason: string }}
 */
export function editNotAppliedNotice(result, { source = 'user', sure = true } = {}, { t, te, locale = '' }) {
  const code = [result?.code, result?.errorCode, result?.error, result?.message]
    .find((c) => typeof c === 'string' && /^[A-Z][A-Z0-9_]+$/.test(c)) || ''
  const key = ['editor.inputErrors.', 'editor.sheetErrors.'].map((p) => p + code).find((k) => code && te(k))
  const named = result?.detail && typeof result.detail === 'object' ? result.detail : {}
  const raw = String(result?.message || result?.error || '')
  const readable = raw !== code && isUiLanguage(raw, locale)
  const unsure = !sure || result?.outcomeUnknown === true
  const title = unsure || PARTIAL.has(code) ? 'titleUnsure' : source === 'ai' ? 'titleAi' : 'title'
  const reason = result?.outcomeUnknown ? t('editor.notApplied.reasonUnsure') : key ? t(key, named) : result?.localReason ? result.localReason : source === 'ai' ? t('editor.notApplied.reasonAi')
    : readable ? raw : t('editor.notApplied.' + (unsure ? 'reasonUnsure' : 'reason'))
  return { title: t('editor.notApplied.' + title), reason }
}
