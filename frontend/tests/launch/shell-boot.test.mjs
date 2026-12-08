// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2055 S2a (spec readiness/specs/S2-cold-start.md): shell-first cold start. A desktop that has shown the
// workbench before goes there at once; the backend wait (same probe, same deadline) moves into one shared promise;
// a backend that never comes up still ends on the launch failure page.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { waitBackend, startBackendWait, backendWait, resetBackendWait } from '../../src/pages/launch/shellBoot.js'

const clock = () => { let t = 0; return { now: () => t, sleep: async (ms) => { t += ms } } }

test('the wait resolves with the first answer and tells the page once that it is still booting', async () => {
  const c = clock(); let calls = 0; let told = 0
  const status = await waitBackend({ ...c, probe: async () => { if (++calls < 4) throw new Error('refused'); return { unlocked: true } }, onWaiting: () => told++ })
  assert.deepEqual(status, { unlocked: true })
  assert.equal(calls, 4)
  assert.equal(told, 1)
})

test('a backend that never answers ends in null at the same 90 s deadline', async () => {
  const c = clock()
  const status = await waitBackend({ ...c, probe: async () => { throw new Error('refused') } })
  assert.equal(status, null)
  assert.ok(c.now() >= 90000 && c.now() < 90000 + 1500)
})

test('one shared wait: the workbench sees the wait the launch page started, and nothing once it settled', async () => {
  resetBackendWait()
  assert.equal(backendWait(), null, 'not launched shell-first: the workbench does not wait')
  let release
  const gate = new Promise((r) => { release = r })
  const w = startBackendWait({ probe: () => gate, sleep: async () => {} })
  assert.equal(startBackendWait({ probe: async () => 'second', sleep: async () => {} }), w, 'idempotent while running')
  assert.equal(backendWait(), w)
  release({ ok: 1 })
  assert.deepEqual(await w, { ok: 1 })
  await Promise.resolve()
  assert.equal(backendWait(), null)
})

const launch = readFileSync(new URL('../../src/pages/launch/launch.vue', import.meta.url), 'utf8')
const boot = launch.slice(launch.indexOf('async boot() {'), launch.indexOf('backendWaitOptions(onWaiting) {'))

test('launch: shell first only on the first boot of a machine that has shown the workbench, after the host check', () => {
  const shellFirst = boot.indexOf('if (firstBoot && hasRailPluginCache(uniStorage)) {')
  assert.ok(shellFirst > 0)
  assert.ok(shellFirst > boot.indexOf("hostKind === 'bridge-missing'"), 'browser and bridge-missing routing come first')
  assert.ok(shellFirst < boot.indexOf('await this.waitLicenseStatus()'), 'classic wait (first install, Retry) unchanged after it')
  assert.match(boot.slice(shellFirst, shellFirst + 300), /startBackendWait\(this\.backendWaitOptions\(\)\)[\s\S]*reLaunch\(\{ url: '\/pages\/project-overview\/project-overview' \}\)/)
})

test('launch: ?failed=1 shows the failure page without polling, and Retry takes the classic path', () => {
  const onLoad = launch.slice(launch.indexOf('onLoad(query) {'), launch.indexOf('beforeUnmount() {'))
  assert.match(onLoad, /query\.failed === '1'[\s\S]*this\.bootCount = 1[\s\S]*this\.failed = true[\s\S]*return/)
})

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')

test('workbench: a failed shell-first wait goes to the launch failure page; success runs the identity check', () => {
  const m = page.slice(page.indexOf('startShellFirst() {'), page.indexOf('replayPendingRailTap() {'))
  assert.match(m, /const wait = backendWait\(\)/)
  assert.match(m, /if \(!status\) \{ this\.leaveWorkbench\('\/pages\/launch\/launch\?failed=1'\)/)
  assert.match(m, /getLocalIdentityStatus\(\)[\s\S]*needsSelection[\s\S]*\/pages\/identity\/identity/)
  assert.match(page, /onLoad\(query\) \{\n\s*this\.initializeChatViewMode\?\.\(query \|\| \{\}\)\n\s*this\.startShellFirst\?\.\(\)/)
})
