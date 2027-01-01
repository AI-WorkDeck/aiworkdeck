// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// What the local database's note says to the user (dev-board#3130, desktop/main/services/database-note.js).

/** Rounded up, so that freeing exactly this much is enough; isolated for right-to-left text. */
export function roomText(bytes) {
  const big = bytes >= 1e9
  return `\u2066${big ? Math.ceil(bytes / 1e8) / 10 : Math.max(1, Math.ceil(bytes / 1e6))} ${big ? 'GB' : 'MB'}\u2069`
}

export function databaseMessage(database, t) {
  if (database.stopped === 'space') return t('onboarding.launch.databaseNoSpace', { size: roomText(database.missingBytes) })
  if (database.stopped === 'folder') return t('onboarding.launch.databaseFolder')
  return t('onboarding.launch.' + (database.stopped ? 'databaseCopyFailed' : 'databaseUnreadable'))
}
