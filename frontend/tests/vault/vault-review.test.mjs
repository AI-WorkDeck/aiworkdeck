// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #1879 review fixes (frontend side).
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createVaultNoteAdapter } from '../../src/components/vault/vaultNoteAdapter.js'
import { parseWikiInner } from '../../src/utils/vaultLinks.js'
import { vaultTabMethods } from '../../src/pages/project-overview/vaultTab.js'
import { flushDirtyEditors } from '../../src/pages/project-overview/flushDirtyEditors.js'

function fakeDisk() {
  const files = { 'A.md': { content: 'a', revision: 'ra' }, 'B.md': { content: 'b', revision: 'rb' } }
  const writes = []
  return {
    files, writes,
    read: async (p) => ({ content: files[p].content, revision: files[p].revision }),
    write: async (p, text, rev) => {
      writes.push({ p, text, rev })
      if (files[p].revision !== rev) { const e = new Error('409'); e.data = { error: 'conflict', revision: files[p].revision }; throw e }
      files[p] = { content: text, revision: 'r-' + text }
      return { revision: files[p].revision }
    },
  }
}

test('review 1: a late save of note A goes to A with A\'s revision even after B is open', async () => {
  const disk = fakeDisk()
  const a = createVaultNoteAdapter('A.md', disk)
  await a.load()
  const b = createVaultNoteAdapter('B.md', disk) // 宿主已切到 B
  await b.load()
  await a.save('a edited') // A 编辑器卸载时的兜底保存
  assert.deepEqual(disk.writes[0], { p: 'A.md', text: 'a edited', rev: 'ra' })
  assert.equal(disk.files['A.md'].content, 'a edited')
  assert.equal(disk.files['B.md'].content, 'b')
})

test('review 1: "load the version on disk" discards the old adapter, so its unmount save writes nothing', async () => {
  const disk = fakeDisk()
  const a = createVaultNoteAdapter('A.md', disk)
  await a.load()
  a.discard()
  await a.save('stale local text')
  assert.equal(disk.writes.length, 0)
})

test('review 1: conflicts surface as err.conflict and never overwrite', async () => {
  const disk = fakeDisk()
  let conflicted = null
  const a = createVaultNoteAdapter('A.md', { ...disk, onConflict: (p) => { conflicted = p } })
  await a.load()
  disk.files['A.md'] = { content: 'from obsidian', revision: 'rx' }
  await assert.rejects(a.save('mine'), (e) => e.conflict === true)
  assert.equal(conflicted, 'A.md')
  assert.equal(disk.files['A.md'].content, 'from obsidian')
})

test('review 1/3: editor binds the adapter at mount and honours read-only notes', async () => {
  const src = readFileSync(new URL('../../src/components/PlainTextEditor.vue', import.meta.url), 'utf8')
  assert.match(src, /this\._vault = this\.vault/)
  assert.doesNotMatch(src.replace(/if \(this\.vault\) return true/, '').replace(/this\._vault = this\.vault/, ''), /this\.vault\b/)
  assert.match(src, /this\._vault\.readOnly\) extensions\.push\(EditorState\.readOnly\.of\(true\)/)
  const disk = fakeDisk()
  const ro = createVaultNoteAdapter('A.md', { ...disk, read: async () => ({ content: 'x', revision: 'r', readOnly: true, readOnlyReason: 'not_utf8' }) })
  await ro.load()
  assert.equal(ro.readOnly, true)
  await ro.save('y')
  assert.equal(disk.writes.length, 0)
})

test('review 2: [[Acme\\|alias]] inside a table resolves to Acme', () => {
  assert.deepEqual(parseWikiInner('Acme\\|Acme Ltd'), { target: 'Acme', heading: null, alias: 'Acme Ltd' })
})

test('review 9: the vault editor is flushed by flushDirtyEditors (project switch, logout, quit)', async () => {
  const wb = { ...vaultTabMethods }
  let flushed = 0
  const editor = { file: { id: null, name: 'A.md' }, dirty: true, saving: false, flushSave: async () => { flushed++; editor.dirty = false; return true } }
  wb.registerVaultEditor(editor)
  assert.equal(wb._plainTextRefs.vault, editor)
  const r = await flushDirtyEditors({}, wb._plainTextRefs, { timeoutMs: 0 })
  assert.equal(flushed, 1)
  assert.equal(r.failed, 0)
  wb.registerVaultEditor(null)
  assert.equal(wb._plainTextRefs.vault, undefined)
  const ws = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
  assert.match(ws, /inject: \{ registerVaultEditor/)
  const po = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(po, /registerVaultEditor: \(inst\) => this\.registerVaultEditor\(inst\)/)
})
