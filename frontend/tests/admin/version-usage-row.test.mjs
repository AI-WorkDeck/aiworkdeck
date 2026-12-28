// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2792: Settings shows how much disk space version history uses, without waiting for the count.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const read = (path) => readFileSync(new URL(path, import.meta.url), 'utf8')
const sfc = read('../../src/components/settings/VersionUsageRow.vue')
const pane = read('../../src/components/admin/AdminPane.vue')
const zh = (await import('../../src/locales/zh-CN/admin.js')).default

function row(answers) {
  const calls = []
  const timers = []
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
  }
  const body = sfc.match(/export default (\{[\s\S]*?\n\})\n<\/script>/)[1]
  // eslint-disable-next-line no-new-func
  const component = new Function(...Object.keys(deps), `return ${body}`)(...Object.values(deps))
  const vm = { ...component.data(), ...component.methods, $t: (key, args) => (args ? `${key}:${args.size}` : key) }
  return { vm, calls, timers, component }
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

test('the row is registered in Settings, under the storage location', () => {
  assert.match(pane, /import VersionUsageRow from '@\/components\/settings\/VersionUsageRow\.vue'/)
  assert.match(pane, /components: \{[\s\S]*?\n    VersionUsageRow,/)
  assert.match(pane, /admin\.storageSectionTitle[\s\S]*?<VersionUsageRow v-if="storageLocation\.available" \/>[\s\S]*?<\/SettingsSection>/)
})
