// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2204: when this project's history folder belongs to another project, the backend refuses
// (kind FOREIGN_REPOSITORY, repoPath). The pane must say what to do in the UI language and name the folder,
// not the generic 「请稍后重试」 - retrying can never fix it.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/version/VersionPanel.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')
const foreign = () => Object.assign(new Error('belongs to a different project'),
  { code: 1, kind: 'FOREIGN_REPOSITORY', repoPath: '/data/repos/project-1.git' })

function setup(getStatus) {
  const toasts = []
  const options = new Function('getVersionStatus', 'shouldAcceptResponse', 'checkCloud', 'uni', 'setTimeout',
    'WorkSessionBar', 'VersionTimeline', 'DraftList', 'AdoptConflictDialog', 'CloudSyncBar', body)(
    getStatus, (seq, latest) => seq === latest, async () => ({ data: {} }),
    { showToast: (o) => toasts.push(o.title) }, (fn) => fn(), {}, {}, {}, {}, {})
  const vm = { ...options.data(), projectId: 7, $t: (key) => key, $emit() {} }
  for (const [name, fn] of Object.entries(options.methods)) vm[name] = fn.bind(vm)
  vm.fetchDrafts = async () => {}
  vm.fetchCloudState = async () => {}
  return { vm, toasts }
}

test('a foreign history folder: inline recovery text with the folder, no generic toast', async () => {
  const { vm, toasts } = setup(async () => { throw foreign() })
  await vm.refresh()
  assert.equal(vm.loadError, true)
  assert.equal(vm.foreignRepoPath, '/data/repos/project-1.git')
  assert.deepEqual(toasts, [])
  assert.match(source, /foreignRepoPath \? \$t\('version\.foreignRepositoryDesc', \{ path: foreignRepoPath \}\)/)
})

test('once the folder is moved and the read succeeds, the recovery text is gone', async () => {
  let moved = false
  const { vm } = setup(async () => { if (!moved) throw foreign(); return { data: { enabled: true } } })
  await vm.refresh()
  moved = true
  await vm.refresh()
  assert.equal(vm.loadError, false)
  assert.equal(vm.foreignRepoPath, '')
})

test('every locale names the folder', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name)
  assert.ok(locales.length >= 20)
  for (const l of locales) {
    const text = readFileSync(new URL(`${l}/version.js`, dir), 'utf8')
    const line = text.split('\n').find((x) => x.includes('foreignRepositoryDesc'))
    assert.ok(line && line.includes('{path}'), `${l} is missing foreignRepositoryDesc with {path}`)
  }
})
