// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// When the backend cannot read the local database it leaves a note next to it (DesktopDatabaseBackup.java,
// dev-board#3130): where the database is, which the app did not clear or replace, and where the copies are. The
// pages get it with the backend health and tell the user.
const fs = require('fs')
const path = require('path')

const NOTE = 'local.unreadable.json'
// A backend that never got to its start cannot remove the note of an earlier run; only notes of this run count.
const shellStartedAt = Date.now() - process.uptime() * 1000

function withDatabaseNote(health, { dir = require('../awd-home').dataDir(), since = shellStartedAt } = {}) {
  if (health.ok) return health
  let note
  try { note = JSON.parse(fs.readFileSync(path.join(dir, NOTE), 'utf8')) } catch (e) { return health }
  if (!note || typeof note.file !== 'string' || !(Date.parse(note.at) >= since)) return health
  // The backup folder only when there is a copy in it.
  return { ...health, database: { file: note.file, backupDir: note.latestBackup ? String(note.backupDir) : '' } }
}

module.exports = { withDatabaseNote, NOTE }
