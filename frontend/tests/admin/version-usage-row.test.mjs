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
  const deps = {
    SettingsRow: {},
    VersionSpaceRow: {},
    getVersionUsage: async (refresh) => {
      calls.push(refresh)
      const answer = answers.shift()
      if (answer instanceof Error) throw answer
      return answer
    },
    setTimeout: (fn, ms) => timers.push({ fn, ms }),
    clearTimeout: () => {},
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
  return { vm, calls, timers, component, uniListeners, winListeners, docListeners }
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

test('#3059: refreshes usage when returning to Settings or window regains focus, and removes listeners on unmount', async () => {
  const { vm, calls, component, uniListeners, winListeners, docListeners } = row([
    answer({ totalBytes: 10 }),
    answer({ totalBytes: 20 }),
    answer({ totalBytes: 30 }),
    answer({ totalBytes: 40 }),
  ])
  component.mounted.call(vm)
  await Promise.resolve()
  assert.equal(calls.length, 1)
  assert.ok(uniListeners.has('awd:settings-activated'), 'must listen to awd:settings-activated')
  assert.ok(winListeners.has('focus'), 'must listen to window focus')
  assert.ok(docListeners.has('visibilitychange'), 'must listen to document visibilitychange')

  await uniListeners.get('awd:settings-activated')()
  await winListeners.get('focus')()
  await docListeners.get('visibilitychange')()
  assert.deepEqual(calls, [true, true, true, true])

  component.beforeUnmount.call(vm)
  assert.equal(uniListeners.size, 0, 'uni listener must be removed on unmount')
  assert.equal(winListeners.size, 0, 'window listener must be removed on unmount')
  assert.equal(docListeners.size, 0, 'document listener must be removed on unmount')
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
