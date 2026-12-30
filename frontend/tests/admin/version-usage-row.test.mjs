// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2792, #3059, #3060, #3061: Settings shows version history disk usage under a dedicated Storage section,
// refreshes when returning to Settings, places Change Location next to Current Location, and explains shared space plainly.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (path) => readFileSync(new URL(path, import.meta.url), 'utf8')
const sfc = read('../../src/components/settings/VersionUsageRow.vue')
const pane = read('../../src/components/admin/AdminPane.vue')
const overview = read('../../src/pages/project-overview/project-overview.vue')
const appCommands = read('../../src/config/commands/app.js')
const menuBridge = read('../../src/utils/appMenuBridge.js')
const zh = (await import('../../src/locales/zh-CN/admin.js')).default

function row(answers, env = {}) {
  const calls = []
  const timers = []
  const uniListeners = new Map()
  const winListeners = new Map()
  const docListeners = new Map()
  let now = env.startTime ?? 10000
  const deps = {
    SettingsRow: {},
    VersionSpaceRow: {},
    getVersionUsage: async (refresh) => {
      calls.push(refresh)
      const answer = answers.shift()
      if (answer instanceof Error) throw answer
      return answer
    },
    setTimeout: (fn, ms) => {
      const id = timers.length + 1
      timers.push({ id, fn, ms })
      return id
    },
    clearTimeout: () => {},
    Date: { now: () => now },
    uni: {
      $on: (ev, fn) => uniListeners.set(ev, fn),
      $off: (ev, fn) => { if (uniListeners.get(ev) === fn) uniListeners.delete(ev) },
    },
    window: {
      addEventListener: (ev, fn) => winListeners.set(ev, fn),
      removeEventListener: (ev, fn) => { if (winListeners.get(ev) === fn) winListeners.delete(ev) },
    },
    document: {
      hidden: false,
      addEventListener: (ev, fn) => docListeners.set(ev, fn),
      removeEventListener: (ev, fn) => { if (docListeners.get(ev) === fn) docListeners.delete(ev) },
      ...env.document,
    },
  }
  const body = sfc.match(/export default (\{[\s\S]*?\n\})\n<\/script>/)[1]
  // eslint-disable-next-line no-new-func
  const component = new Function(...Object.keys(deps), `return ${body}`)(...Object.values(deps))
  const vm = { ...component.data(), ...component.methods, $t: (key, args) => (args ? `${key}:${args.size}` : key) }
  return { vm, calls, timers, component, uniListeners, winListeners, docListeners, advance: (ms) => { now += ms } }
}
const answer = (over) => ({ counting: false, counted: true, incomplete: false, totalBytes: 0, upTo: false, approximate: false, projects: [], ...over })

test('asks for a new count once, then only looks for the result until it is ready', async () => {
  const { vm, calls, timers } = row([answer({ counting: true, counted: false }), answer({ totalBytes: 5 })])
  await vm.load(true)
  assert.equal(vm.usage.counted, false)
  assert.equal(timers.length, 1)
  await timers[0].fn()
  assert.deepEqual(calls, [true, false])
  assert.equal(vm.usage.totalBytes, 5)
  assert.equal(timers.length, 1)
})

test('#3059: window focus + visibilitychange share a throttle, while settings-activated and release bypass it', async () => {
  const { vm, calls, component, uniListeners, winListeners, docListeners, advance } = row([
    answer({ totalBytes: 10 }),
    answer({ totalBytes: 20 }),
    answer({ totalBytes: 30 }),
    answer({ totalBytes: 40 }),
    answer({ totalBytes: 50 }),
  ])
  component.mounted.call(vm)
  await Promise.resolve()
  assert.deepEqual(calls, [true])
  assert.ok(uniListeners.has('awd:settings-activated'), 'must listen to awd:settings-activated')
  assert.ok(winListeners.has('focus'), 'must listen to window focus')
  assert.ok(docListeners.has('visibilitychange'), 'must listen to document visibilitychange')

  // Returning to the window fires both visibilitychange and focus within milliseconds: only one recount should fire
  advance(6000)
  await docListeners.get('visibilitychange')()
  await winListeners.get('focus')()
  assert.deepEqual(calls, [true, true], 'focus + visibilitychange together must fire at most once within throttle interval')

  // Returning again after throttle window triggers one more recount
  advance(6000)
  await winListeners.get('focus')()
  assert.deepEqual(calls, [true, true, true])

  // Explicit settings-activated and post-release/stop load(true) bypass the window throttle immediately
  await uniListeners.get('awd:settings-activated')()
  await vm.load(true)
  assert.deepEqual(calls, [true, true, true, true, true])

  component.beforeUnmount.call(vm)
  assert.equal(uniListeners.size, 0, 'uni listener must be removed on unmount')
  assert.equal(winListeners.size, 0, 'window listener must be removed on unmount')
  assert.equal(docListeners.size, 0, 'document listener must be removed on unmount')
})

test('PR #2889 review: refresh requested while counting is queued and runs once the current round finishes', async () => {
  const { vm, calls, timers } = row([
    answer({ counting: true, counted: true, totalBytes: 200 }),
    answer({ counting: false, counted: true, totalBytes: 200 }),
    answer({ counting: false, counted: true, totalBytes: 120 }),
  ])
  await vm.load(true)
  assert.deepEqual(calls, [true])
  assert.equal(vm.usage.counting, true)

  // Release completes while the earlier count is still running -> queued instead of dropped
  await vm.load(true)
  assert.deepEqual(calls, [true], 'must wait for the running count instead of firing a dropped refresh')
  assert.equal(vm.recountPending, true)

  // Current round finishes -> immediately triggers one follow-up refresh
  await timers.at(-1).fn()
  assert.deepEqual(calls, [true, false, true])
  assert.equal(vm.usage.totalBytes, 120)
  assert.equal(vm.recountPending, false)
})

test('PR #2889 review: usage load failure shows error + retry and keeps VersionSpaceRow rendered', async () => {
  const { vm, calls } = row([new Error('500'), answer({ totalBytes: 42, projects: [{ id: 1, name: '甲', bytes: 42 }] })])
  await vm.load(true)
  assert.equal(vm.usage, null)
  assert.equal(vm.loadError, true)
  assert.match(sfc, /v-if="usage \|\| loadError"/)
  assert.match(sfc, /admin\.versionUsageLoadFailed/)
  assert.match(sfc, /common\.retry/)

  await vm.load(true)
  assert.equal(vm.loadError, false)
  assert.equal(vm.usage.totalBytes, 42)
  assert.deepEqual(calls, [true, true])
})

test('PR #2889 review: AdminPane Storage shows error + retry when location fails, drops unused account loads, fixes RTL path', async () => {
  const storageBlock = pane.match(/<scroll-view v-else-if="activeNav === 'storage'"[\s\S]*?<\/scroll-view>/)[0]
  assert.match(storageBlock, /v-else-if="storageLocationError"/)
  assert.match(storageBlock, /admin\.storageLoadFailed/)
  assert.match(storageBlock, /common\.retry/)

  // Load failure sets storageLocationError, retry clears it
  const start = pane.indexOf('    async loadStorageLocation() {')
  const method = pane.slice(start, pane.indexOf('\n    },', start) + 6)
  let shouldFail = true
  const loadFn = new Function('getStorageLocation', `return ({${method}}).loadStorageLocation`)(async () => {
    if (shouldFail) throw new Error('500')
    return { path: '/data/cache', custom: false, available: true }
  })
  const vm = { storageLocation: { path: '', custom: false, available: true }, storageLocationError: false }
  await loadFn.call(vm)
  assert.equal(vm.storageLocationError, true)
  shouldFail = false
  await loadFn.call(vm)
  assert.equal(vm.storageLocationError, false)
  assert.equal(vm.storageLocation.path, '/data/cache')

  // Unused loadStorageLocation calls removed from account branch & _onWalletRefresh
  const walletRefresh = pane.slice(pane.indexOf('this._onWalletRefresh ='), pane.indexOf("uni.$on('awd:wallet-refresh'"))
  assert.doesNotMatch(walletRefresh, /loadStorageLocation/)
  const navTapAccount = pane.slice(pane.indexOf("if (nav.key === 'account') {"), pane.indexOf("if (nav.key === 'storage') {"))
  assert.doesNotMatch(navTapAccount, /loadStorageLocation/)

  // Storage path forced LTR for RTL locales
  const pathCss = pane.match(/\.storage-path\s*\{[\s\S]*?\}/)[0]
  assert.match(pathCss, /direction:\s*ltr/)
  assert.match(pathCss, /unicode-bidi:\s*isolate/)
})

test('PR #2889 review: nl-NL versionUsageUpToNote references Maximaal and zh-CN uses 你的文件 consistently', async () => {
  const nl = (await import('../../src/locales/nl-NL/admin.js')).default
  assert.match(nl.versionUsageUpToNote, /Maximaal/)
  assert.doesNotMatch(nl.versionUsageUpToNote, /'Tot'/)
  assert.match(zh.versionUsageHint, /^你的文件的历史版本/)
  assert.doesNotMatch(zh.versionUsageHint, /您文件/)
})

test('#3059: re-activating an already-open Settings tab in project-overview notifies Settings to refresh', () => {
  const openFn = overview.slice(overview.indexOf('openSettingsTab(opts)'), overview.indexOf('onAvatarMenuAccount()'))
  assert.match(openFn, /uni\.\$emit\('awd:settings-activated'\)/)
})

test('stops asking when Settings is closed', async () => {
  const { vm, timers, component } = row([answer({ counting: true })])
  const pending = vm.load(true)
  component.beforeUnmount.call(vm)
  await pending
  assert.equal(timers.length, 0)
  assert.equal(vm.usage, null)
})

test('shows no number after an error', async () => {
  const { vm } = row([answer({ counting: true, totalBytes: 9 }), new Error('offline')])
  await vm.load(true)
  await vm.load(false)
  assert.equal(vm.usage, null)
})

test('sizes are readable, and say "up to" when files share space', () => {
  const { vm } = row([])
  assert.equal(vm.sizeText(0, false), '0 KB')
  assert.equal(vm.sizeText(1, false), '1 KB')
  assert.equal(vm.sizeText(300 * 1024 * 1024, false), '300 MB')
  assert.equal(vm.sizeText(1.5 * 1024 ** 3, true), 'admin.versionUsageUpTo:1.5 GB')
})

test('an estimate says "about", also when files share space', () => {
  const { vm } = row([])
  assert.equal(vm.sizeText(4096, false, true), 'admin.versionUsageAbout:4 KB')
  assert.equal(vm.sizeText(4096, true, true), 'admin.versionUsageAbout:4 KB')
  assert.match(sfc, /sizeText\(usage\.totalBytes, usage\.upTo, usage\.approximate\)/)
  assert.match(sfc, /sizeText\(project\.bytes, project\.upTo, usage\.approximate\)/)
})

test('when nothing could be counted there are words instead of "0 KB"', () => {
  assert.match(sfc, /v-else-if="usage\.incomplete && !usage\.projects\.length"[^>]*>\{\{ \$t\('admin\.versionUsageUnknown'\) \}\}/)
})

// The first of the row's v-if / v-else-if / v-else texts that applies, as Vue would choose it
function shown(usage) {
  const { vm } = row([])
  vm.usage = usage
  vm.$t = (key, args = {}) => zh[key.replace('admin.', '')].replace(/\{(\w+)\}/g, (_, name) => args[name])
  // eslint-disable-next-line no-new-func
  const run = (code) => new Function('vm', `with (vm) { return (${code}) }`)(vm)
  const texts = sfc.match(/<SettingsRow[\s\S]*?<\/SettingsRow>/)[0]
    .matchAll(/<text (?:v-(?:else-)?if="([^"]*)"|v-else) class="version-usage-size">\{\{ (.*?) \}\}<\/text>/g)
  for (const [, condition, text] of texts) if (!condition || run(condition)) return run(text)
}

test('a finished count that found nothing says so, and never "0 KB"', () => {
  assert.equal(shown(answer()), '没有找到版本记录')
})

test('the other states keep their words', () => {
  const projects = [{ id: 7, name: '甲项目', bytes: 2048, upTo: false }]
  assert.equal(shown(answer({ counting: true, counted: false })), zh.versionUsageCounting)
  assert.equal(shown(answer({ incomplete: true })), '未能统计')
  assert.equal(shown(answer({ totalBytes: 2048, projects })), '2 KB')
  assert.equal(shown(answer({ totalBytes: 2048, projects, incomplete: true })), '2 KB')
  assert.equal(shown(answer({ totalBytes: 2048, projects, upTo: true })), '最多 2 KB')
})

test('#3061: Storage is a standalone section under System, not duplicated under Account', () => {
  assert.equal(zh.navStorage, '存储空间')
  assert.match(pane, /storage:\s*'admin\.navStorage'/)
  assert.match(pane, /\{\s*key:\s*'storage',\s*label:\s*this\.\$t\('admin\.navStorage'\),\s*group:\s*'system',\s*desktopOnly:\s*true\s*\}/)
  assert.match(pane, /<scroll-view v-else-if="activeNav === 'storage'"[\s\S]*?admin\.storageSectionTitle[\s\S]*?<VersionUsageRow v-if="storageLocation\.available" \/>[\s\S]*?<\/SettingsSection>[\s\S]*?<\/scroll-view>/)

  // Must not remain inside activeNav === 'account'
  const accountBlock = pane.match(/<scroll-view[\s\S]*?v-else-if="activeNav === 'account'"[\s\S]*?<\/scroll-view>/)[0]
  assert.doesNotMatch(accountBlock, /admin\.storageSectionTitle/, 'storage section must not stay duplicated in Account')
  assert.doesNotMatch(accountBlock, /<VersionUsageRow/, 'VersionUsageRow must not stay duplicated in Account')

  // Command palette / menu jump updated for storage
  assert.match(appCommands, /id:\s*'app\.storage'/)
  assert.match(appCommands, /存储空间/)
  assert.match(menuBridge, /case 'openStorage':[\s\S]*?arg:\s*'storage'/)
})

test('#3060: Change Location sits beside Current Location and before VersionUsageRow', () => {
  const storageBlock = pane.match(/<scroll-view v-else-if="activeNav === 'storage'"[\s\S]*?<\/scroll-view>/)
  assert.ok(storageBlock, 'storage scroll-view must exist')
  const html = storageBlock[0]
  const currentIdx = html.indexOf("admin.storageCurrentLabel")
  const changeIdx = html.indexOf("admin.changeLocationButton")
  const moveNoteIdx = html.indexOf("admin.storageMoveNotePrefix")
  const usageIdx = html.indexOf("<VersionUsageRow")
  assert.ok(currentIdx >= 0 && changeIdx > currentIdx, 'changeLocationButton must follow storageCurrentLabel')
  assert.ok(moveNoteIdx > changeIdx, 'storageMoveNote must follow changeLocationButton')
  assert.ok(usageIdx > moveNoteIdx, 'VersionUsageRow must come after storage location and its Change Location controls')
})
