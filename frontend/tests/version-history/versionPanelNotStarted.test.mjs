// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2536: when version recording could not start by itself, the versions view says so in one plain line
// (UNSAFE: the history folder holds something we must not touch; REPAIR_FAILED: automatic attempts used up).
// Nothing is shown while a repair may still succeed.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/version/VersionPanel.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')

function setup(status) {
  const options = new Function('getVersionStatus', 'shouldAcceptResponse', 'checkCloud', 'uni', 'setTimeout',
    'WorkSessionBar', 'VersionTimeline', 'DraftList', 'AdoptConflictDialog', 'CloudSyncBar', body)(
    async () => ({ data: status() }), (seq, latest) => seq === latest, async () => ({ data: {} }),
    { showToast() {} }, (fn) => fn(), {}, {}, {}, {}, {})
  const vm = { ...options.data(), projectId: 7, $t: (key) => key, $emit() {} }
  for (const [name, fn] of Object.entries(options.methods)) vm[name] = fn.bind(vm)
  vm.fetchDrafts = async () => {}
  vm.fetchCloudState = async () => {}
  return vm
}

test('the status reason reaches the panel, and clears once recording is on', async () => {
  let data = { enabled: false, notStartedReason: 'UNSAFE' }
  const vm = setup(() => data)
  await vm.refresh()
  assert.equal(vm.notStartedReason, 'UNSAFE')
  data = { enabled: false, notStartedReason: null }   // a repair in progress: nothing shown
  await vm.refresh()
  assert.equal(vm.notStartedReason, null)
  data = { enabled: true, notStartedReason: 'REPAIR_FAILED' }
  await vm.refresh()
  assert.equal(vm.notStartedReason, null)
})

test('one line per reason; the button only where it can help', () => {
  assert.match(source, /v-if="notStartedReason"[^>]*>\{\{ \$t\(notStartedReason === 'UNSAFE' \? 'version\.notStartedUnsafe' : 'version\.notStartedRepairFailed'\) \}\}/)
  assert.match(source, /v-if="notStartedReason !== 'UNSAFE'" class="awd-btn awd-btn-primary" @tap="enable"/)
})

test('every locale has both lines', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isDirectory()).map((d) => d.name)
  assert.ok(locales.length >= 20)
  for (const l of locales) {
    const text = readFileSync(new URL(`${l}/version.js`, dir), 'utf8')
    for (const key of ['notStartedUnsafe', 'notStartedRepairFailed']) {
      assert.ok(text.includes(key), `${l} is missing ${key}`)
    }
  }
})
