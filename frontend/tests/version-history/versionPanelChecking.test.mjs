// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2536 (second review of PR 2430): on first open the backend's check of a half-made repository is queued,
// so status says CHECKING. The panel shows no turn-on prompt meanwhile and asks again about once a second (bounded),
// so the unsafe line appears without the lawyer reopening anything. After 30 fast asks it keeps asking every 30 s
// (our own young staging lock can take up to 5 minutes to heal) until the state resolves or the panel closes.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const source = readFileSync(new URL('../../src/components/version/VersionPanel.vue', import.meta.url), 'utf8')
const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
const body = script.replace(/^import\s[\s\S]*?from\s+'[^']+'\s*;?\s*$/gm, '').replace('export default', 'return')

function setup(status) {
  const timers = []
  const options = new Function('getVersionStatus', 'shouldAcceptResponse', 'checkCloud', 'uni', 'setTimeout',
    'WorkSessionBar', 'VersionTimeline', 'DraftList', 'AdoptConflictDialog', 'CloudSyncBar', body)(
    async () => ({ data: status() }), (seq, latest) => seq === latest, async () => ({ data: {} }),
    { showToast() {} }, (fn, ms) => { timers.push({ fn, ms }); return timers.length }, {}, {}, {}, {}, {})
  const vm = { ...options.data(), projectId: 7, $t: (key) => key, $emit() {} }
  for (const [name, fn] of Object.entries(options.methods)) vm[name] = fn.bind(vm)
  vm.fetchDrafts = async () => {}
  vm.fetchCloudState = async () => {}
  return { vm, timers, options }
}

test('while the backend is checking the panel asks again, then shows the unsafe line', async () => {
  let calls = 0
  const { vm, timers } = setup(() => (++calls <= 2 ? { enabled: false, notStartedReason: 'CHECKING' } : { enabled: false, notStartedReason: 'UNSAFE' }))
  await vm.refresh()
  assert.equal(vm.notStartedReason, 'CHECKING')
  assert.equal(timers.length, 1)
  assert.equal(timers[0].ms, 1000)
  timers.shift().fn(); await new Promise((r) => setImmediate(r))
  timers.shift().fn(); await new Promise((r) => setImmediate(r))
  assert.equal(vm.notStartedReason, 'UNSAFE')
  assert.equal(timers.length, 0, 'no more asking once the answer is in')
})

test('after 30 fast asks it keeps asking slowly, until the answer is in', async () => {
  let checking = true
  let calls = 0
  const { vm, timers } = setup(() => { calls += 1; return { enabled: false, notStartedReason: checking ? 'CHECKING' : 'UNSAFE' } })
  await vm.refresh()
  const delays = []
  while (delays.length < 35) {
    assert.equal(timers.length, 1, 'still asking after ' + delays.length + ' asks')
    const t = timers.shift()
    delays.push(t.ms)
    t.fn(); await new Promise((r) => setImmediate(r))
  }
  assert.deepEqual(delays.slice(0, 30), Array(30).fill(1000))
  assert.deepEqual(delays.slice(30), Array(5).fill(30000), 'then every 30 s')
  checking = false
  timers.shift().fn(); await new Promise((r) => setImmediate(r))
  assert.equal(vm.notStartedReason, 'UNSAFE')
  assert.equal(timers.length, 0, 'stops once the state resolves')
  assert.equal(calls, 37)
})

test('closing the panel stops the asking', async () => {
  let calls = 0
  const { vm, timers, options } = setup(() => { calls += 1; return { enabled: false, notStartedReason: 'CHECKING' } })
  await vm.refresh()
  assert.equal(timers.length, 1)
  options.beforeUnmount.call(vm)
  timers.shift().fn(); await new Promise((r) => setImmediate(r))
  assert.equal(calls, 1, 'a timer that fires after close does not ask again')
  assert.equal(timers.length, 0)
})

test('a new project starts without the previous project\'s asks', async () => {
  let calls = 0
  const { vm, timers, options } = setup(() => { calls += 1; return { enabled: false, notStartedReason: 'CHECKING' } })
  await vm.refresh()
  for (let i = 0; i < 31; i++) { timers.shift().fn(); await new Promise((r) => setImmediate(r)) }
  assert.equal(vm.checkingPolls, 32)
  assert.equal(timers.length, 1)
  const seqBefore = vm.refreshSeq
  vm.projectId = 8
  options.watch.projectId.call(vm, 8, 7)
  assert.equal(vm.checkingTimer, null)
  assert.equal(vm.checkingPolls, 0)
  assert.equal(vm.refreshSeq, seqBefore + 1, 'an in-flight refresh for the previous project is ignored')
  timers.shift().fn(); await new Promise((r) => setImmediate(r))
  assert.equal(calls, 32, 'the old project\'s timer does not ask again')
})

test('no turn-on prompt while checking', () => {
  assert.match(source, /v-else-if="!enabled && notStartedReason === 'CHECKING'"[^>]*>\{\{ \$t\('version\.loadingHistory'\) \}\}<\/view>/)
})
