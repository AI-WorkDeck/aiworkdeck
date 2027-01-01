// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// The numeric badge counts changed files (unsaved + this work session's autosaves, same set as the quit dialog), never commits or cloud uploads.
export function versionEntryState(t, { status = {}, cloud, conflict = false, unavailable = false, review = 0, queued = false, unreachable = (text) => text } = {}) {
  const count = status.enabled ? Math.max(0, Math.floor(Number(status.changedCount) || 0)) : 0
  const details = []
  if (unavailable) details.push(t('version.entryUnavailable'))
  else if (count) details.push(t('version.pendingFileCount', { count }, count))
  else if (status.enabled && status.working && !status.onDraft) details.push(t('version.changesAutoRecorded'))
  if (conflict) details.push(t('version.pendingChoice'))
  // 已自动合入的相邻段落还没过目（mergeNeighborNotices.js）：小角标，点开过一次才消失
  const reviewCount = Math.max(0, Math.floor(Number(review) || 0))
  if (reviewCount) details.push(t('version.mergeNeighborsPending', { count: reviewCount }))
  // C50: a 交稿 queued while offline is waiting to upload, not an error
  const waiting = !!(cloud?.linked && queued && (cloud.offline || cloud.pendingUpload))
  if (cloud?.linked) {
    if (waiting) details.push(unreachable(t('workbench.collabQueuedOffline')))
    else if (cloud.offline) details.push(unreachable(t('version.libraryUnreachable')))
    else {
      if (cloud.pendingUpload) details.push(t('version.pendingCloudUpload'))
      if (cloud.remoteAhead) details.push(t('version.pendingCloudUpdate'))
    }
  }
  const badge = unavailable || conflict ? '!'
    : count ? (count > 99 ? '99+' : String(count))
      : waiting ? '↑'
      : cloud?.linked && cloud.offline ? '!'
        : cloud?.linked && cloud.pendingUpload && cloud.remoteAhead ? '↕'
          : cloud?.linked && cloud.pendingUpload ? '↑'
            : cloud?.linked && cloud.remoteAhead ? '↓'
              : reviewCount ? '•'
                : status.enabled && status.working && !status.onDraft ? '·' : ''
  return {
    badge,
    attention: unavailable || conflict || (!waiting && !!(cloud?.linked && cloud.offline)),
    title: [t('version.controlEntry'), ...details, t('version.openProjectChanges')].join(' · '),
  }
}
