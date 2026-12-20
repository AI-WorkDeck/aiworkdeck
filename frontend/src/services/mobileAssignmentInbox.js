// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Mobile 「待你决定」 standing-assignment inbox API client & pure optimistic state helpers (dev-board#2509 Slice 3).
import api from '@/services/api.js'

const unwrap = result => (result && typeof result.code !== 'undefined' ? result.data : result)

export const OFFLINE_STATUSES = Object.freeze(['OFFLINE', 'NO_DESKTOP', 'TIMEOUT'])

export function isOfflineStatus(status) {
  return OFFLINE_STATUSES.includes(String(status || '').toUpperCase())
}

export function buildInboxQuery({ projectId = null, status = 'pending', deviceId = '', limit = 50 } = {}) {
  const parts = []
  if (projectId != null && String(projectId).trim() !== '') {
    parts.push(`projectId=${encodeURIComponent(String(projectId).trim())}`)
  }
  if (status) {
    parts.push(`status=${encodeURIComponent(String(status).trim())}`)
  }
  if (deviceId && String(deviceId).trim() !== '') {
    parts.push(`deviceId=${encodeURIComponent(String(deviceId).trim())}`)
  }
  if (limit != null && Number.isFinite(Number(limit))) {
    parts.push(`limit=${encodeURIComponent(String(Math.max(1, Math.min(100, Number(limit)))))}`)
  }
  return parts.length ? `?${parts.join('&')}` : ''
}

export function fetchMobileAssignmentInbox(options = {}) {
  return api.request({
    url: `/api/mobile/assignments/inbox${buildInboxQuery(options)}`,
    method: 'GET',
    accountPrompt: false,
    timeout: 30000,
  }).then(unwrap)
}

export function fetchMobileAssignmentEntry(id, { deviceId = '' } = {}) {
  const qs = deviceId ? `?deviceId=${encodeURIComponent(deviceId)}` : ''
  return api.request({
    url: `/api/mobile/assignments/inbox/${encodeURIComponent(id)}${qs}`,
    method: 'GET',
    accountPrompt: false,
    timeout: 30000,
  }).then(unwrap)
}

/** decision: 'ACCEPTED' | 'IGNORED' | 'PENDING' (undo ignore only; ACCEPTED is terminal immutable). */
export function decideMobileAssignmentEntry(id, decision, { deviceId = '' } = {}) {
  const body = { decision, ...(deviceId ? { deviceId } : {}) }
  return api.request({
    url: `/api/mobile/assignments/inbox/${encodeURIComponent(id)}/decision`,
    method: 'POST',
    data: body,
    accountPrompt: false,
    timeout: 30000,
  }).then(unwrap)
}

/**
 * Pure optimistic state transition for instant (< 0.5 s) UI feedback when tapping 接受 / 忽略 / 撤销.
 * Enforces Slice 1's terminal ACCEPTED immutability on the client as well as the backend.
 * Returns { ok, snapshot, nextPendingCount, errorKey } so callers can roll back cleanly on server error.
 */
export function applyOptimisticDecision(entries, entryId, nextDecision, currentPendingCount) {
  const list = Array.isArray(entries) ? entries : []
  const index = list.findIndex(item => item && String(item.id) === String(entryId))
  if (index < 0) {
    return { ok: false, errorKey: 'mobileInbox.actionFailed' }
  }
  const target = list[index]
  const prevDecision = target.decision || 'PENDING'
  if (prevDecision === 'ACCEPTED' && nextDecision !== 'ACCEPTED') {
    return { ok: false, errorKey: 'mobileInbox.acceptedImmutable' }
  }
  const snapshot = {
    decision: prevDecision,
    read: target.read,
    pendingCount: currentPendingCount,
  }
  let nextPendingCount = currentPendingCount
  if (typeof currentPendingCount === 'number' && Number.isFinite(currentPendingCount)) {
    const wasPending = prevDecision === 'PENDING'
    const willBePending = nextDecision === 'PENDING'
    if (wasPending && !willBePending) nextPendingCount = Math.max(0, currentPendingCount - 1)
    else if (!wasPending && willBePending) nextPendingCount = currentPendingCount + 1
  }
  target.decision = nextDecision
  if (nextDecision !== 'PENDING') target.read = true
  return { ok: true, snapshot, nextPendingCount, entry: target }
}

/** Format an ISO-8601 lastSeenAt timestamp into a calm human-readable local string. */
export function formatOfflineTimestamp(iso, locale = 'zh-CN') {
  if (!iso) return ''
  const date = new Date(iso)
  if (!Number.isFinite(date.getTime())) return ''
  try {
    return new Intl.DateTimeFormat(locale, {
      month: 'short',
      day: 'numeric',
      hour: '2-digit',
      minute: '2-digit',
      hour12: false,
    }).format(date)
  } catch (_) {
    return date.toLocaleString()
  }
}
