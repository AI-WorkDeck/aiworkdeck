// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// When the backend cannot read the local database it leaves a note next to it (DesktopDatabaseBackup.java,
// dev-board#3130): where the database is, which the app did not clear or replace, and where the copies are. The
// pages get it with the backend health and tell the user.
// It also leaves a note when it ended because the database has to be corrected and could not be copied first
// (`stopped`), and keeps one up to date while it makes such a copy, which takes as long as the disk needs.
const fs = require('fs')
const path = require('path')

const NOTE = 'local.unreadable.json'
const COPYING = 'local.copying.json'
const COPYING_FRESH_MS = 60000
// A backend that never got to its start cannot remove the note of an earlier run; only notes of this run count.
const shellStartedAt = Date.now() - process.uptime() * 1000

const dataDir = () => require('../awd-home').dataDir()
const read = (dir, name) => { try { return JSON.parse(fs.readFileSync(path.join(dir, name), 'utf8')) } catch (e) { return null } }

function readNote(dir, since) {
  const note = read(dir, NOTE)
  return note && typeof note.file === 'string' && Date.parse(note.at) >= since ? note : null
}

/** The backend is copying the database right now. One that got stuck or was killed stops saying so. */
function databaseCopying({ dir = dataDir(), now = Date.now() } = {}) {
  return Math.abs(now - Date.parse(read(dir, COPYING)?.at)) < COPYING_FRESH_MS
}

/** The backend started at `since` ended by itself, before it changed anything. */
function databaseStopped({ dir = dataDir(), since = shellStartedAt } = {}) {
  return !!readNote(dir, since)?.stopped
}

function withDatabaseNote(health, { dir = dataDir(), since = shellStartedAt } = {}) {
  if (health.ok) return health
  if (databaseCopying({ dir })) return { ...health, copying: true }
  // While the backend restarts, the note is still the one of the run before.
  const note = health.state === 'restarting' ? null : readNote(dir, since)
  if (!note) return health
  // The backup folder only when there is a copy in it.
  const database = { file: note.file, backupDir: note.latestBackup ? String(note.backupDir) : '' }
  if (note.stopped) Object.assign(database, { stopped: String(note.stopped), missingBytes: Number(note.missingBytes) || 0 })
  return { ...health, database }
}

module.exports = { withDatabaseNote, databaseCopying, databaseStopped, NOTE, COPYING }
