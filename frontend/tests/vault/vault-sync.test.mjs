// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { syncStateKey, syncActive, lockedFolderOf, isFolderLocked, historyRows, localAiLocks } from '../../src/components/vault/vaultSync.js'

test('sync state labels and activity', () => {
  assert.equal(syncStateKey({ state: 'offline' }), 'vault.syncOffline')
  assert.equal(syncStateKey(null), 'vault.syncOff')
  assert.equal(syncStateKey({ state: 'weird' }), 'vault.syncError')
  assert.equal(syncActive({ state: 'idle' }), true)
  assert.equal(syncActive({ state: 'paused' }), true)
  assert.equal(syncActive({ state: 'signed_out' }), false)
  assert.equal(syncActive({ state: 'off' }), false)
  // server without vault sync (website not deployed yet): neutral "stored on this computer only", no controls
  assert.equal(syncStateKey({ state: 'unavailable' }), 'vault.syncOff')
  assert.equal(syncActive({ state: 'unavailable' }), false)
})

test('locks apply to the folder and everything below, case-insensitively', () => {
  const locks = [{ folder: 'Clients/Acme' }]
  assert.equal(lockedFolderOf('clients/acme/memo.md', locks), 'Clients/Acme')
  assert.equal(lockedFolderOf('Clients/Acme', locks), 'Clients/Acme')
  assert.equal(lockedFolderOf('Clients/AcmeX/memo.md', locks), null)
  assert.equal(isFolderLocked('clients/acme', locks), true)
  assert.equal(isFolderLocked('Clients', locks), false)
})

test('history rows: newest first, the head is not restorable, reverts are labelled', () => {
  const rows = historyRows([
    { id: 3, op: 'update', revertOf: 1, authorName: 'Li', createdAt: '2026-12-01T08:00:00Z' },
    { id: 2, op: 'update', authorName: 'Wang' },
    { id: 1, op: 'create', authorId: 'u1' },
  ])
  assert.deepEqual(rows.map((r) => [r.id, r.opKey, r.author, r.restorable]), [
    [3, 'vault.opRevert', 'Li', false], [2, 'vault.opUpdate', 'Wang', true], [1, 'vault.opCreate', 'u1', true],
  ])
})

test('workspace wires sync status, history and lock UI', () => {
  const ws = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
  assert.match(ws, /event === 'vault_sync'/)
  assert.match(ws, /revertVaultFile\(this\.openPath, h\.id\)/)
  assert.match(ws, /readOnlyReason === 'folder_locked'/)
  assert.doesNotMatch(ws, /[\u{1F300}-\u{1FAFF}]/u, 'no emoji in the vault UI')
})

test('after leaving a team one line says that its files are no longer updated (dev-board#2669)', () => {
  const vue = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
  assert.match(vue, /v-if="info && info\.leftPath"[^>]*:title="info\.leftPath">\s*<text>\{\{ \$t\('vault\.leftTeam'\) \}\}/)
  // without a team the title does not say "team"
  const home = readFileSync(new URL('../../src/components/vault/VaultHome.vue', import.meta.url), 'utf8')
  assert.match(vue, /info\.scope === 'personal' \? 'vault\.railLabel' : 'vault\.teamVault'/)
  assert.match(home, /team && !team\.team \? 'vault\.railLabel' : 'vault\.teamVault'/)
  // unsaved text survives the change of the folder
  const reset = vue.slice(vue.indexOf("if (event === 'vault_reset') {"))
  assert.ok(reset.indexOf('this._editor.dirty') < reset.indexOf('this.noteAdapter = null'))
  assert.match(vue, /if \(shown && shown\.path !== this\.info\.path\) this\.homeKey\+\+/, 'also when it changes while the tab opens')
  assert.ok(reset.indexOf('this.homeKey++') < reset.indexOf('this._editor.dirty'), 'the start page lists the new vault')
})

test('folders for AI on this computer: one that left the list still counts', () => {
  const locks = localAiLocks({ folders: ['Matters/Acme'], unlisted: ['Matters/Beta'] })
  assert.equal(lockedFolderOf('matters/acme/memo.md', locks), 'Matters/Acme')
  assert.equal(lockedFolderOf('Matters/Beta', locks), 'Matters/Beta')
  assert.equal(lockedFolderOf('Matters/Gamma', locks), null)
  assert.deepEqual(localAiLocks(null), [])
})
