// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { withDatabaseNote, NOTE } = require('../main/services/database-note')

const down = { state: 'failed', ok: false, owned: true }
function folder(t, note) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'database-note-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  if (note !== undefined) fs.writeFileSync(path.join(dir, NOTE), typeof note === 'string' ? note : JSON.stringify(note))
  return dir
}
const note = (extra = {}) => ({ at: '2026-12-31T02:00:00Z', file: '/data/local.mv.db', backupDir: '/data/database-backups',
  latestBackup: 'local-20261231-090000-daily.mv.db', ...extra })
const since = Date.parse('2026-12-31T01:59:00Z')

test('a backend that could not read the database: the health says where it and the copies are', (t) => {
  assert.deepEqual(withDatabaseNote(down, { dir: folder(t, note()), since }),
    { ...down, database: { file: '/data/local.mv.db', backupDir: '/data/database-backups' } })
  assert.equal(withDatabaseNote(down, { dir: folder(t, note({ latestBackup: null })), since }).database.backupDir, '',
    'no copy yet: no folder to point at')
})

test('a healthy backend, no note, an unreadable note and a note of an earlier run add nothing', (t) => {
  const healthy = { state: 'healthy', ok: true }
  assert.equal(withDatabaseNote(healthy, { dir: folder(t, note()), since }), healthy)
  for (const content of [undefined, '{', 'null', note({ at: '2026-12-31T01:58:00Z' }), note({ at: undefined }), note({ file: undefined })]) {
    assert.equal(withDatabaseNote(down, { dir: folder(t, content), since }), down)
  }
})
