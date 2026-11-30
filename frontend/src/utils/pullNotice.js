// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * C40 (D2 audit 11-29): when a pull brings a 「两份都留」 version (a colleague's, or the lawyer's own choice), the
 * lawyer's file may now hold someone else's text and their own text may sit in the copy. The backend sends one
 * sentence per such version (which file holds whose text); it is shown in a dialog, not a toast that fades.
 */
export function showKeepBothNotes(t, data) {
  const notes = (data && Array.isArray(data.notes) ? data.notes : []).filter(Boolean)
  if (!notes.length) return false
  uni.showModal({ title: t('version.pulledLatest'), content: notes.join('\n'), showCancel: false })
  return true
}

/** 取回 succeeded: the 「两份都留」 dialog when there is one, otherwise the usual 「已取回最新稿」 toast. */
export function showPulled(t, data) {
  if (!showKeepBothNotes(t, data)) uni.showToast({ title: t('version.pulledLatest'), icon: 'none' })
}
