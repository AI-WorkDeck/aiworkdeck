// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// #1879 takeover review (c): unsaved edits survive a failed flush; a reconnect re-reads the vault.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const sfc = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
const method = (name) => {
  const m = sfc.match(new RegExp(`\\n    (async )?${name}\\([^)]*\\) \\{[\\s\\S]*?\\n    \\},\\n`))
  assert.ok(m, `method ${name} not found`)
  return m[0].trim().replace(/,$/, '')
}
// eslint-disable-next-line no-new-func
const methods = new Function('uni', `return { ${method('openNote')}, ${method('flushOpenNote')}, ${method('renameEntry')} }`)

function workspace(flushResult) {
  const toasts = []
  const vm = {
    ...methods({ showToast: (o) => toasts.push(o) }),
    openPath: 'A.md',
    shown: [],
    renamed: [],
    _editor: { flushSave: async () => flushResult },
    $t: (k) => k,
    showNote(p) { this.shown.push(p) },
    displayName: (row) => row.path.replace(/\.md$/, ''),
    askName: async () => 'B',
    isNote: () => true,
  }
  return { vm, toasts }
}

test('c-1: switching notes stays on the note when its save fails (conflict, deleted, offline)', async () => {
  const { vm, toasts } = workspace(false)
  await vm.openNote('B.md')
  assert.deepEqual(vm.shown, [])
  assert.equal(toasts.length, 1)
  const ok = workspace(true)
  await ok.vm.openNote('B.md')
  assert.deepEqual(ok.vm.shown, ['B.md'])
})

test('c-1: rename does not run when the open note cannot be saved', async () => {
  let called = 0
  // renameVaultEntry and noteFileName are module imports in the SFC; the harness supplies them as globals
  globalThis.renameVaultEntry = async () => { called++; return {} }
  globalThis.noteFileName = (n) => n + '.md'
  try {
    const { vm } = workspace(false)
    await vm.renameEntry({ path: 'A.md', dir: false })
    assert.equal(called, 0)
    const { vm: ok } = workspace(true)
    ok.refreshTree = async () => {}
    ok.loadBacklinks = () => {}
    await ok.renameEntry({ path: 'A.md', dir: false })
    assert.equal(called, 1)
  } finally {
    delete globalThis.renameVaultEntry
    delete globalThis.noteFileName
  }
})

test('c-6: an SSE reconnect (second ready) is handled as "anything may have changed"', () => {
  const body = method('onVaultEvent')
  assert.match(body, /event === 'ready'/)
  assert.match(body, /_sawReady/)
  assert.match(body, /data = \{ paths: \[\] \}/)
})
