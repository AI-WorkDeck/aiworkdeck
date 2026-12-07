// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1895 reviewer gaps (frontend side): changing the vault location saves the open note first;
// a per-file download failure is shown with its own text.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { vaultTabMethods } from '../../src/pages/project-overview/vaultTab.js'

const settingSfc = readFileSync(new URL('../../src/components/settings/VaultLocationSetting.vue', import.meta.url), 'utf8')
const method = (sfc, name) => {
  const m = sfc.match(new RegExp(`\\n    (async )?${name}\\([^)]*\\) \\{[\\s\\S]*?\\n    \\},\\n`))
  assert.ok(m, `method ${name} not found`)
  return m[0].trim().replace(/,$/, '')
}

function settingVm({ flushResult }) {
  const log = []
  const deps = {
    uni: { showToast: (o) => log.push('toast:' + o.title) },
    setVaultLocation: async (path) => { log.push('set:' + path); return { path, custom: true } },
    showDialog: async () => ({ confirm: false }),
    vaultErrorText: () => 'err',
  }
  // eslint-disable-next-line no-new-func
  const methods = new Function(...Object.keys(deps), `return { ${method(settingSfc, 'apply')} }`)(...Object.values(deps))
  const vm = {
    ...methods,
    busy: false,
    info: null,
    $t: (k) => k,
    flushVaultEditor: flushResult === undefined ? null : async () => { log.push('flush'); return flushResult },
  }
  return { vm, log }
}

test('gap 1: changing the vault location saves the open note first, then switches', async () => {
  const { vm, log } = settingVm({ flushResult: true })
  await vm.apply('/new/vault')
  assert.deepEqual(log, ['flush', 'set:/new/vault', 'toast:vault.settingsSaved'])
  assert.equal(vm.busy, false)
})

test('gap 1: when the open note cannot be saved, the location is not changed and the user is told why', async () => {
  const { vm, log } = settingVm({ flushResult: false })
  await vm.apply('/new/vault')
  assert.deepEqual(log, ['flush', 'toast:vault.settingsSaveNoteFirst'])
  assert.equal(vm.busy, false)
})

test('gap 1: full-page settings (no workbench, so no open note) switches directly', async () => {
  const { vm, log } = settingVm({})
  await vm.apply('')
  assert.deepEqual(log, ['set:', 'toast:vault.settingsSaved'])
})

test('gap 1: the workbench flushes only the vault editor and reports failure', async () => {
  const saved = []
  const editor = (ok) => ({ file: { path: 'A.md' }, dirty: true, saving: false,
    async flushSave() { saved.push(ok); if (ok) this.dirty = false; return ok } })
  const host = (vault) => ({ ...vaultTabMethods, _plainTextRefs: vault ? { vault, left: editor(true) } : {} })
  assert.equal(await host(null).flushVaultEditor(), true)
  assert.equal(await host(editor(true)).flushVaultEditor(), true)
  assert.equal(await host(editor(false)).flushVaultEditor(), false)
  assert.deepEqual(saved, [true, false]) // the project's own editors are not touched here
  const wb = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(wb, /flushVaultEditor: \(\) => this\.flushVaultEditor\(\)/)
  assert.match(settingSfc, /inject: \{ flushVaultEditor: \{ default: null \}[ ,}]/)
})

test('gap 3: a file that failed to download has its own problem text', () => {
  const ws = readFileSync(new URL('../../src/components/vault/VaultWorkspace.vue', import.meta.url), 'utf8')
  assert.match(method(ws, 'problemKey'), /download_failed: 'vault\.problemDownload'/)
  const en = readFileSync(new URL('../../src/locales/en-US/vault.js', import.meta.url), 'utf8')
  assert.match(en, /problemDownload: .*\{name\}/)
})
