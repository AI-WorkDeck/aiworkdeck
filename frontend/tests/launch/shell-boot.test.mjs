// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2055 S2a (spec readiness/specs/S2-cold-start.md): shell-first cold start. A desktop that has shown the
// workbench before goes there at once; the backend wait (same probe, same deadline) moves into one shared promise;
// a backend that never comes up still ends on the launch failure page.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { waitBackend, startBackendWait, backendWait, resetBackendWait } from '../../src/pages/launch/shellBoot.js'
import { createLocalServiceRetry } from '../../src/utils/localServiceRetry.js'
import { databaseMessage, roomText } from '../../src/utils/databaseNote.js'
import { loadSfcOptions, makeVm } from '../_lib/sfc-options.mjs'

const clock = () => { let t = 0; return { now: () => t, sleep: async (ms) => { t += ms } } }

test('the wait resolves with the first answer and tells the page once that it is still booting', async () => {
  const c = clock(); let calls = 0; let told = 0
  const status = await waitBackend({ ...c, probe: async () => { if (++calls < 4) throw new Error('refused'); return { unlocked: true } }, onWaiting: () => told++ })
  assert.deepEqual(status, { unlocked: true })
  assert.equal(calls, 4)
  assert.equal(told, 1)
})

test('a backend that never answers ends in null at the desktop\'s 120 s deadline (dev-board#2364)', async () => {
  const c = clock()
  const status = await waitBackend({ ...c, probe: async () => { throw new Error('refused') } })
  assert.equal(status, null)
  assert.ok(c.now() >= 120000 && c.now() < 120000 + 1500)
})

test('dev-board#3130: the wait ends early once waiting cannot help, and not before', async () => {
  const c = clock(); let asked = 0
  const status = await waitBackend({ ...c, probe: async () => { throw new Error('refused') }, giveUp: async () => ++asked === 3 })
  assert.equal(status, null)
  assert.equal(asked, 3)
  assert.equal(c.now(), 3000)
  assert.deepEqual(await waitBackend({ ...clock(), probe: async () => ({ ok: 1 }), giveUp: () => assert.fail('the backend answered') }), { ok: 1 })
})

test('dev-board#3130: the limit starts again while the backend copies the database, and still ends the wait after that', async () => {
  const c = clock()
  const status = await waitBackend({ ...c, probe: async () => { throw new Error('refused') }, giveUp: async () => c.now() < 600000 && 'wait' })
  assert.equal(status, null)
  assert.ok(c.now() >= 718500 && c.now() < 723000, String(c.now()))
})

test('dev-board#2364: a probe that hangs is cut off by its own timeout and the next probe answers', { timeout: 3000 }, async () => {
  const c = clock(); let calls = 0
  const status = await waitBackend({
    ...c, probeTimeoutMs: 20,
    probe: () => (++calls === 1 ? new Promise(() => {}) : Promise.resolve({ ok: 1 })),
  })
  assert.deepEqual(status, { ok: 1 })
  assert.equal(calls, 2)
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

test('the blank LOWA spare waits for the backend during a shell-first launch, then schedules as usual', async () => {
  const source = readFileSync(new URL('../../src/pages/project-overview/librePool.js', import.meta.url), 'utf8')
  const body = source.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export const librePoolMethods = \{/, 'return {')
  let release
  let wait = new Promise((r) => { release = r })
  const timers = []
  const methods = new Function('host', 'isDesktopHost', 'setTimeout', 'clearTimeout', 'backendWait', body)(
    { systemMemory: { totalBytes: 32 * 1024 ** 3 } }, () => true, (fn) => { timers.push(fn); return timers.length }, () => {}, () => wait)
  const vm = { libreSpares: [], libreLruKeys: [], leftFiles: [], rightFiles: [], activeFileIdLeft: null, activeFileIdRight: null, splitMode: false, _libreRefs: {}, useLibreEditor: () => true }
  for (const [name, fn] of Object.entries(methods)) vm[name] = fn.bind(vm)
  vm.scheduleLibreSpare(); vm.scheduleLibreSpare()
  assert.equal(timers.length, 0, 'no spare timer while the backend starts')
  wait = null
  release({ ok: 1 })
  await new Promise((r) => setImmediate(r))
  assert.equal(timers.length, 1, 'one spare scheduled once the backend is up (no duplicates from repeated calls)')
})

function libreHarness(getWait) {
  const source = readFileSync(new URL('../../src/pages/project-overview/librePool.js', import.meta.url), 'utf8')
  const body = source.replace(/^\s*import[\s\S]*?from\s*'[^']*'\s*$/gm, '').replace(/export const librePoolMethods = \{/, 'return {')
  const timers = []
  const methods = new Function('host', 'isDesktopHost', 'setTimeout', 'clearTimeout', 'backendWait', body)(
    { systemMemory: { totalBytes: 32 * 1024 ** 3 } }, () => true, (fn) => { timers.push(fn); return timers.length }, () => {}, getWait)
  const vm = { libreSpares: [], libreLruKeys: [], leftFiles: [], rightFiles: [], activeFileIdLeft: null, activeFileIdRight: null, splitMode: false, _libreRefs: {}, useLibreEditor: () => true }
  for (const [name, fn] of Object.entries(methods)) vm[name] = fn.bind(vm)
  return { vm, timers }
}

test('Word, PPT or Excel opened during the boot wait opens cold (no spare to wait for), and settling adds no duplicate spare', async () => {
  let reject
  let wait = new Promise((_, r) => { reject = r })
  const { vm, timers } = libreHarness(() => wait)
  vm.scheduleLibreSpare()
  for (const name of ['合同.docx', '演示.pptx', '台账.xlsx']) {
    const file = { id: name, name, fileSize: 128 }
    vm.maybeAdoptLibreSpare(file)
    assert.equal(vm.libreSpares.length, 0, `${name}: nothing to adopt, the editor component boots its own engine`)
  }
  // The boot wait settles even by rejection; the reschedule runs through the normal guards.
  wait = null
  reject(new Error('boot failed'))
  await new Promise((r) => setImmediate(r))
  assert.equal(timers.length, 1)
  timers.pop()() // idle check → initLibreSpare
  assert.equal(vm.libreSpares.length, 1)
  vm.scheduleLibreSpare(); for (const fn of timers.splice(0)) fn()
  assert.equal(vm.libreSpares.filter((sp) => !sp.file).length, 1, 'an idle spare already exists: no second one')
})

test('a restored plugin tab shows a skeleton while the backend starts, the retry prompt only after (both panes)', () => {
  const branches = page.split('class="pane-content plugin-workspace-pending"').slice(1)
  assert.equal(branches.length, 2)
  for (const b of branches) {
    const block = b.slice(0, b.indexOf('</template>'))
    assert.match(block, /^ :class="\{ 'is-starting': backendStarting \}">/)
    assert.ok(block.indexOf('v-if="backendStarting" class="plugin-workspace-skeleton"') < block.indexOf("panels.pgWorkspaceRetry"))
    assert.match(block, /<template v-else>[\s\S]*pgWorkspacePending[\s\S]*pgWorkspaceRetry/)
  }
  const m = page.slice(page.indexOf('startShellFirst() {'), page.indexOf('replayPendingRailTap() {'))
  assert.match(m, /this\.backendStarting = true\n[\s\S]*?wait\.then\(async \(status\) => \{\n\s*this\.backendStarting = false/)
})

test('a shell-first launch still waiting after 15 s shows a calm notice with details; the deadline is unchanged', () => {
  assert.match(page, /const SHELL_SLOW_START_MS = 15000/)
  const m = page.slice(page.indexOf('startShellFirst() {'), page.indexOf('replayPendingRailTap() {'))
  assert.match(m, /setTimeout\(\(\) => \{ if \(this\.backendStarting\) this\.shellSlowStart = true \}, SHELL_SLOW_START_MS\)/)
  assert.match(m, /this\.backendStarting = false\n\s*clearTimeout\(this\._shellSlowTimer\)\n\s*this\.shellSlowStart = false/)
  const notice = page.slice(page.indexOf('v-if="shellSlowStart"'), page.indexOf('<!-- 主体布局 -->'))
  assert.match(notice, /role="status" aria-live="polite"/)
  assert.match(notice, /workbench\.shellStart\.slow[\s\S]*aria-expanded[\s\S]*workbench\.shellStart\.detailsBody/)
  assert.match(launch, /deadlineMs: emulated \? BACKEND_DEADLINE_MS \* 8 : BACKEND_DEADLINE_MS/, 'hard timeout and failure page unchanged')
})

// ---------------- dev-board#2364: the failure page recovers when the local service becomes healthy ----------------

const flush = async () => { for (let i = 0; i < 8; i++) await new Promise((r) => setImmediate(r)) }

function fakeBackend(state = 'starting') {
  const listeners = new Set()
  let current = { state, ok: state === 'healthy' }
  return {
    listeners,
    getHealth: async () => ({ ...current }),
    onHealthChanged: (cb) => { listeners.add(cb); return () => listeners.delete(cb) },
    restart: async () => {},
    push(next) { current = { state: next, ok: next === 'healthy' }; for (const cb of [...listeners]) cb({ ...current }) },
  }
}

function launchHarness({ desktop = true, backend = fakeBackend() } = {}) {
  const waits = []
  const relaunches = []
  globalThis.uni = { reLaunch: ({ url }) => relaunches.push(url) }
  const licenseCalls = []
  const options = loadSfcOptions(new URL('../../src/pages/launch/launch.vue', import.meta.url), {
    getLicenseStatus: async (o) => { licenseCalls.push(o); return {} },
    getLocalIdentityStatus: async () => ({}),
    isDesktopHost: () => desktop,
    host: desktop ? { backend } : {},
    launchProgress: () => 0, loadExpectedLaunchMs: () => 0, saveLaunchMs: () => {},
    resolveLaunchHost: async () => (desktop ? 'desktop' : 'browser'),
    startBackendWait: () => {}, databaseMessage, waitBackend: (opts) => {
      let settle; const p = new Promise((r) => { settle = r }); waits.push({ opts, settle }); return p
    },
    hasRailPluginCache: () => false,
    uniStorage: {},
    createLocalServiceRetry,
  })
  const vm = makeVm(options)
  vm.startProgress = () => {}
  const unmount = () => options.beforeUnmount.call(vm)
  const load = (query = {}) => options.onLoad.call(vm, query)
  return { vm, waits, relaunches, backend, load, unmount, licenseCalls }
}

test('launch: each probe has its own 5 s timeout and the deadline is 120 s', async () => {
  const h = launchHarness()
  const opts = h.vm.backendWaitOptions()
  assert.equal(opts.probeTimeoutMs, 5000)
  assert.equal(opts.deadlineMs, 120000)
  await opts.probe()
  assert.deepEqual(h.licenseCalls, [{ timeout: 5000 }], 'the request itself is aborted too')
})

test('launch: a failed launch reboots once when the local service becomes healthy', async () => {
  const h = launchHarness()
  h.load(); await flush()
  assert.equal(h.waits.length, 1)
  h.waits[0].settle(null); await flush()
  assert.equal(h.vm.failed, true)
  h.backend.push('healthy'); await flush()
  assert.equal(h.waits.length, 2, 'rebooted by itself')
  assert.equal(h.vm.failed, false)
  h.backend.push('healthy'); await flush()
  assert.equal(h.waits.length, 2, 'a repeated healthy snapshot is not a second reboot')
  h.waits[1].settle({}); await flush()
  assert.deepEqual(h.relaunches, ['/pages/project-overview/project-overview'])
  h.unmount()
})

test('launch: no reboot while a boot runs; healthy during the boot reboots once after it fails, then waits', async () => {
  const h = launchHarness()
  h.load(); await flush()
  h.backend.push('healthy'); await flush()
  assert.equal(h.waits.length, 1, 'no second boot while one is running')
  h.waits[0].settle(null); await flush()
  assert.equal(h.waits.length, 2, 'the healthy seen during the boot reboots once after it failed')
  h.waits[1].settle(null); await flush()
  assert.equal(h.vm.failed, true, 'a failed reboot returns to the failure page')
  assert.equal(h.waits.length, 2, 'and waits for the next down → healthy (no loop on a healthy service)')
  h.unmount()
})

test('launch: healthy → down → healthy twice gives at most one reboot per transition, none after success', async () => {
  const h = launchHarness()
  h.load(); await flush()
  h.waits[0].settle(null); await flush()
  for (let round = 1; round <= 2; round++) {
    h.backend.push('degraded'); await flush()
    h.backend.push('healthy'); await flush()
    h.backend.push('healthy'); await flush()
    assert.equal(h.waits.length, round + 1, `round ${round}: exactly one reboot`)
    h.waits[round].settle(null); await flush()
    assert.equal(h.vm.failed, true)
  }
  h.backend.push('degraded'); await flush()
  h.backend.push('healthy'); await flush()
  h.waits[3].settle({}); await flush()
  assert.equal(h.vm.failed, false)
  h.backend.push('degraded'); await flush()
  h.backend.push('healthy'); await flush()
  assert.equal(h.waits.length, 4, 'no reboot once the launch succeeded')
  h.unmount()
})

test('launch: ?failed=1 with the service already healthy reboots once; unmount unsubscribes', async () => {
  const h = launchHarness({ backend: fakeBackend('healthy') })
  h.load({ failed: '1' }); await flush()
  assert.equal(h.waits.length, 1, 'one reboot from the getHealth() check')
  h.waits[0].settle(null); await flush()
  assert.equal(h.waits.length, 1, 'still healthy: no second reboot')
  assert.equal(h.backend.listeners.size, 1, 'one listener, not stacked per boot')
  h.unmount()
  assert.equal(h.backend.listeners.size, 0)
})

test('launch: a browser (no desktop host) never subscribes and never reboots', async () => {
  const backend = fakeBackend('healthy')
  const h = launchHarness({ desktop: false, backend })
  h.load({ failed: '1' }); await flush()
  backend.push('degraded'); backend.push('healthy'); await flush()
  assert.equal(h.waits.length, 0)
  assert.equal(backend.listeners.size, 0)
  h.unmount()
})

test('launch: the page takes no input, so a reboot cannot lose typed text', () => {
  const template = launch.slice(0, launch.indexOf('<script>'))
  assert.doesNotMatch(template, /<input|<textarea|v-model|contenteditable/)
  const reboot = launch.slice(launch.indexOf('watchServiceRecovery() {'), launch.indexOf('async retry() {'))
  assert.match(reboot, /retry: \(\) => this\.boot\(\)/, 'reboots in place (no page reload)')
})

test('launch: manual Retry racing the automatic relaunch runs exactly one launch (booting guard)', async () => {
  const backend = fakeBackend('degraded')
  let finishRestart
  backend.restart = () => new Promise((r) => { finishRestart = r })
  const h = launchHarness({ backend })
  h.load({ failed: '1' }); await flush()
  assert.equal(h.waits.length, 0)
  const retrying = h.vm.retry() // awaits the restart while the failure page still shows
  await flush()
  h.backend.push('restarting'); h.backend.push('healthy'); await flush()
  assert.equal(h.waits.length, 1, 'the service came back during the restart: the automatic relaunch started')
  finishRestart(); await retrying; await flush()
  assert.equal(h.waits.length, 1, 'Retry did not start a second launch next to it: one probe sequence')
  h.waits[0].settle({}); await flush()
  assert.deepEqual(h.relaunches, ['/pages/project-overview/project-overview'], 'one navigation')
  h.unmount()
})

test('launch: a recovery while a failed boot is still unwinding is kept for after it (isBusy)', async () => {
  const h = launchHarness()
  h.load(); await flush()
  h.waits[0].settle(null)
  // The boot has set failed but not yet left boot(): failed && booting for a few microtasks.
  for (let i = 0; i < 50 && !(h.vm.failed && h.vm.booting); i++) await Promise.resolve()
  assert.ok(h.vm.failed && h.vm.booting, 'reached the window between the failure and the end of boot()')
  h.backend.push('healthy')
  await flush()
  assert.equal(h.waits.length, 2, 'the recovery was not spent on a boot() call that the guard drops; it relaunched once after')
  h.waits[1].settle(null); await flush()
  assert.equal(h.waits.length, 2)
  h.unmount()
})

test('localServiceRetry: a non-healthy snapshot drops a credit earned while the load was fine', async () => {
  const backend = fakeBackend('starting')
  let failedState = false; let retries = 0
  const r = createLocalServiceRetry({ backend, retry: () => { retries++ }, isFailed: () => failedState })
  backend.push('healthy') // credit held: nothing has failed yet
  backend.push('degraded') // the service went down again: that credit is stale
  failedState = true
  r.failed(); await flush()
  assert.equal(retries, 0, 'no retry on a stale credit while the service is down')
  backend.push('healthy'); await flush()
  assert.equal(retries, 1, 'the next healthy retries once')
  r.dispose()
})

test('launch: a local database that cannot be opened ends the wait and shows where it and the copies are (dev-board#3130)', async () => {
  const database = { file: '/data/local.mv.db', backupDir: '/data/database-backups' }
  let health = { state: 'restarting', ok: false }
  let changed
  const host = { backend: { getHealth: async () => health, onStatus: () => () => {}, onHealthChanged: (fn) => { changed = fn; return () => {} } } }
  const vm = makeVm(loadSfcOptions(new URL('../../src/pages/launch/launch.vue', import.meta.url), { host, isDesktopHost: () => true }))
  const { giveUp } = vm.backendWaitOptions()
  assert.equal(await giveUp(), false, 'a backend that is only slow is waited for')
  health = { ...health, database }
  assert.equal(await giveUp(), true)
  assert.deepEqual(vm.database, database)

  vm.database = null
  vm.subscribeBackendStatus()
  changed({ state: 'healthy', ok: true })
  assert.equal(vm.database, null)
  changed(health)
  assert.deepEqual(vm.database, database, 'the note may come after the page is shown')

  const template = launch.slice(0, launch.indexOf('<script>'))
  for (const part of ['databaseText', 'database.file', 'databaseBackups', 'database.backupDir', 'databaseNoBackup']) assert.ok(template.includes(part), part)
})

test('launch: while the database is copied the page says so and waits; a failure page that finds a copy running waits too (dev-board#3130)', async () => {
  const h = launchHarness()
  let health = { state: 'starting', ok: false, copying: true }
  h.backend.getHealth = async () => health
  h.load({ failed: '1' }); await flush()
  assert.equal(h.waits.length, 1, 'back to waiting')
  assert.equal(h.vm.failed, false)
  const { giveUp } = h.waits[0].opts
  assert.equal(await giveUp(), 'wait')
  assert.equal(h.vm.copying, true)
  health = { state: 'starting', ok: false }
  assert.equal(await giveUp(), false)
  assert.equal(h.vm.copying, false, 'copied: starting as usual')
  assert.match(launch, /copying \? \$t\('onboarding\.launch\.databaseCopying'\) : statusText/)

  health = { state: 'starting', ok: false, copying: true }
  assert.equal(await h.vm.backendWaitOptions().giveUp(), true, 'the workbench hands over to this page')

  // Only read through: nothing to say, so both wait where they are, without the limit of 120 s.
  health = { state: 'starting', ok: false, reading: true }
  assert.equal(await giveUp(), 'wait')
  assert.equal(await h.vm.backendWaitOptions().giveUp(), 'wait')
  assert.equal(h.vm.copying, false)
  h.unmount()
})

test('launch: Retry after the database could not be copied shows the wait at once, not the old failure (dev-board#3130)', async () => {
  const h = launchHarness()
  const database = { file: '/data/local.mv.db', backupDir: '', stopped: 'space', missingBytes: 1.01e9 }
  let restarts = 0
  h.backend.getHealth = async () => ({ state: 'failed', ok: false, database })
  h.backend.restart = () => { restarts++; return new Promise(() => {}) } // copies for minutes
  h.load({ failed: '1' }); await flush()
  assert.deepEqual(h.vm.database, database)
  h.vm.retry(); await flush()
  assert.equal(restarts, 1)
  assert.equal(h.waits.length, 1)
  assert.equal(h.vm.failed, false)
  assert.equal(h.vm.database, null)
  h.unmount()
})

test('the message for a database that was not opened names the missing space, never less than is missing (dev-board#3130)', () => {
  const t = (key, values) => key.split('.').pop() + (values ? ' ' + values.size : '')
  assert.equal(databaseMessage({ stopped: 'space', missingBytes: 1.01e9 }, t), 'databaseNoSpace \u20661.1 GB\u2069')
  assert.equal(databaseMessage({ stopped: 'copy', missingBytes: 0 }, t), 'databaseCopyFailed')
  assert.equal(databaseMessage({ stopped: 'folder', missingBytes: 0 }, t), 'databaseFolder')
  assert.equal(databaseMessage({}, t), 'databaseUnreadable')
  assert.equal(roomText(1), '\u20661 MB\u2069')
  assert.equal(roomText(300000001), '\u2066301 MB\u2069')
  assert.equal(roomText(1e9), '\u20661 GB\u2069')
})
