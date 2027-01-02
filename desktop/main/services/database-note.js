// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// When the backend cannot read the local database it leaves a note next to it (DesktopDatabaseBackup.java,
// dev-board#3130): where the database is, which the app did not clear or replace, and where the copies are. The
// pages get it with the backend health and tell the user.
// It also leaves a note when it ended because the database has to be corrected and could not be copied first
// (`stopped`), and keeps one up to date while it makes such a copy, which takes as long as the disk needs. Another
// one is for the time H2 reads through the whole file, which it does after an unclean end.
// The note is on its output as well: with no space left on the disk there is no file.
const fs = require('fs')
const path = require('path')
const { StringDecoder } = require('node:string_decoder')

const NOTE = 'local.unreadable.json'
const COPYING = 'local.copying.json'
const READING = 'local.reading.json'
const FRESH_MS = 60000
// A backend that never got to its start cannot remove the note of an earlier run; only notes of this run count.
const shellStartedAt = Date.now() - process.uptime() * 1000

const dataDir = () => require('../awd-home').dataDir()
const read = (dir, name) => { try { return JSON.parse(fs.readFileSync(path.join(dir, name), 'utf8')) } catch (e) { return null } }

const LINE = 'AWD_DATABASE_NOTE '
let told = null // by the backend started last

/** Keeps the note this backend writes on its output. */
function watchDatabaseNote(launch) {
  const decoder = new StringDecoder('utf8')
  let pending = ''
  told = null
  launch.process.stdout?.on('data', (chunk) => {
    const lines = (pending + decoder.write(chunk)).split('\n')
    pending = lines.pop()
    if (pending.length > 65536) pending = ' ' // not a note; the rest of the line must not look like one
    for (const line of lines) {
      if (!line.startsWith(LINE)) continue
      try { told = { ...JSON.parse(line.slice(LINE.length)), at: new Date().toISOString() } } catch (e) { /* not a note */ }
    }
  })
}

function readNote(dir, since) {
  const usable = (note) => note && typeof note.file === 'string' && Date.parse(note.at) >= since
  return [told, read(dir, NOTE)].find(usable) || null
}

const fresh = (dir, name, now) => Math.abs(now - Date.parse(read(dir, name)?.at)) < FRESH_MS

/** The backend is copying the database right now. One that got stuck or was killed stops saying so. */
function databaseCopying({ dir = dataDir(), now = Date.now() } = {}) {
  return fresh(dir, COPYING, now)
}

/** The backend is copying the database or reading through it: the limit for its start does not count this time. */
function databaseBusy({ dir = dataDir(), now = Date.now() } = {}) {
  return fresh(dir, COPYING, now) || fresh(dir, READING, now)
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
  // Nothing to tell the user, but the page that waits has a limit of its own.
  if (!note) return ['starting', 'restarting'].includes(health.state) && databaseBusy({ dir }) ? { ...health, reading: true } : health
  // The backup folder only when there is a copy in it, or when it is what the user has to look after.
  const database = { file: note.file, backupDir: note.latestBackup || note.stopped === 'folder' ? String(note.backupDir) : '' }
  if (note.stopped) Object.assign(database, { stopped: String(note.stopped), missingBytes: Number(note.missingBytes) || 0 })
  return { ...health, database }
}

module.exports = { watchDatabaseNote, withDatabaseNote, databaseCopying, databaseBusy, databaseStopped, NOTE, COPYING, READING }
