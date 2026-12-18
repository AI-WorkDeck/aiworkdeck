// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Standing instructions (交办, dev-board#2509): reading the message-center entries a run leaves, and the badge count.
// Pure and dependency-free so node tests import it directly.

export const ASSIGNMENT_SOURCE = 'assignment'

export const isAssignmentNotice = notice => !!notice && notice.sourceId === ASSIGNMENT_SOURCE

/**
 * A run that did not finish. The entry says so through `kind: 'ASSIGNMENT_FAILED'` (or `status: 'FAILED'`, either
 * top level or on the target); entries from a backend that sends neither read as successful.
 */
export function isFailedAssignmentNotice(notice) {
  if (!isAssignmentNotice(notice)) return false
  const status = String(notice.status || notice.target?.status || '').toUpperCase()
  return notice.kind === 'ASSIGNMENT_FAILED' || status === 'FAILED'
}

/** A file the assistant gave up on as unreadable (no model call): the entry carries `target.failureCode: 'UNREADABLE'`. */
export const isUnreadableAssignmentNotice = notice =>
  isAssignmentNotice(notice) && String(notice.target?.failureCode || '').toUpperCase() === 'UNREADABLE'

/** What started the run (「答辩状.docx」/「每天 09:00」): the notice carries it as `target.triggerLabel`. */
export const assignmentTriggerLabel = notice => {
  const value = notice && (notice.target?.triggerLabel ?? notice.triggerLabel)
  return typeof value === 'string' ? value.trim() : ''
}

/**
 * Assignment entries that arrived since `sinceMs` and were not seen before, newest first. Marks them seen.
 * Entries from before the app opened are not news.
 */
export function takeNewAssignmentNotices(notices, seen, sinceMs) {
  const fresh = []
  if (!Array.isArray(notices)) return fresh
  for (const notice of notices) {
    if (!isAssignmentNotice(notice) || !notice.id || seen.has(notice.id)) continue
    seen.add(notice.id)
    const created = Date.parse(notice.createdAt)
    if (Number.isFinite(created) && created >= sinceMs) fresh.push(notice)
  }
  return fresh
}

const n = value => Math.max(0, Number(value) || 0)

/**
 * The avatar badge: unread conversations plus every notice that still asks for something (unread, or waiting to be
 * handled). With `attention` (notices that are unread or pending, each counted once) the sum is exact; without it the
 * larger of the two notice counts is used, so an unread pending entry is never counted twice.
 */
export function messageBadgeCount(counts) {
  if (!counts || typeof counts !== 'object') return 0
  const notices = Number.isFinite(Number(counts.attention)) && counts.attention !== null && counts.attention !== ''
    ? n(counts.attention)
    : Math.max(n(counts.unreadNotifications), n(counts.pending))
  return n(counts.unreadMessages) + notices
}
