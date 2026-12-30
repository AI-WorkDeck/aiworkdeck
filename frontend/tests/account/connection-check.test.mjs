// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「检查连接」（dev-board#1918）：真实 <script> + 真实模板渲染；接口用桩。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { compile } from '@vue/compiler-dom'
import { parse } from '@vue/compiler-sfc'
import * as Vue from 'vue'
import { renderToString } from '@vue/server-renderer'

const read = (rel) => readFileSync(new URL(rel, import.meta.url), 'utf8')
const { template, script } = parse(read('../../src/components/settings/ConnectionCheck.vue')).descriptor
const RELAY = 'relay.example.test:443'
const SITE = 'www.example.test:443'

function mount(answer, writeText = async () => {}) {
  const log = []
  const options = new Function('checkConnection', 'navigator', 'uni', script.content.replace(/^import .*$/gm, '').replace('export default {', 'return {'))(
    answer,
    { clipboard: { writeText: async (text) => { await writeText(); log.push(['copied', text]) } } },
    { showToast: (o) => log.push(['toast', o.title]), setClipboardData: (o) => log.push(['fallback', o.data]) })
  const vm = Vue.reactive({ ...options.data(), $t: (k, p) => (p ? `${k}:${p.addresses}` : k), ...options.methods })
  for (const [name, get] of Object.entries(options.computed)) Object.defineProperty(vm, name, { get: () => get.call(vm) })
  const render = new Function('Vue', compile(template.content, { mode: 'function', prefixIdentifiers: true, isCustomElement: (t) => /^(view|text)$/.test(t) }).code)(Vue)
  const html = () => {
    const app = Vue.createSSRApp({ setup: () => vm, render })
    app.config.globalProperties.$t = vm.$t
    return renderToString(app)
  }
  return { vm, log, html }
}

const results = (relay, site) => async () => ({ addresses: [{ address: RELAY, result: relay }, { address: SITE, result: site }] })
const count = (text, part) => text.split(part).length - 1

test('all fine: one sentence, no addresses to pass on', async () => {
  const { vm, html } = mount(results('ok', 'ok'))
  assert.doesNotMatch(await html(), /connectionCheck\.ok|example\.test/)
  await vm.onCheck()
  assert.match(await html(), /connectionCheck\.ok/)
  assert.doesNotMatch(await html(), /example\.test|connectionCheck\.copy/)
})

for (const why of ['proxyPassword', 'inspected', 'blocked', 'unreachable']) {
  test(`${why}: says which address and why, and lists every address to allow`, async () => {
    const { vm, log, html } = mount(results(why, 'ok'))
    await vm.onCheck()
    const shown = await html()
    assert.match(shown, new RegExp(`connectionCheck\\.${why}<`))
    assert.doesNotMatch(shown, /connectionCheck\.ok/)
    assert.equal(count(shown, RELAY), 2)
    assert.equal(count(shown, SITE), 1)
    await vm.onCopy()
    assert.deepEqual(log, [['copied', `connectionCheck.itMessage:${RELAY}\n${SITE}`], ['toast', 'common.copied']])
  })
}

test('our own service in trouble: nothing to ask IT for', async () => {
  const { vm, html } = mount(results('serverTrouble', 'ok'))
  await vm.onCheck()
  assert.match(await html(), /connectionCheck\.serverTrouble/)
  assert.doesNotMatch(await html(), /connectionCheck\.(askIt|copy)/)
})

test('one click asks once; the last result goes away while asking; a failed check can be tried again', async () => {
  let asked = 0
  let finish
  const { vm, html } = mount(() => { asked += 1; return new Promise((resolve, reject) => { finish = { resolve, reject } }) })
  const first = vm.onCheck()
  await vm.onCheck()
  assert.equal(asked, 1)
  assert.match(await html(), /disabled[^>]*>connectionCheck\.checking/)
  finish.reject(new Error('offline'))
  await first
  assert.match(await html(), /connectionCheck\.failed/)
  const second = vm.onCheck()
  assert.doesNotMatch(await html(), /connectionCheck\.failed/)
  finish.resolve({ addresses: [{ address: SITE, result: 'ok' }] })
  await second
  assert.match(await html(), /connectionCheck\.ok/)
})

test('copying falls back when the clipboard is refused', async () => {
  const { vm, log } = mount(results('blocked', 'ok'), async () => { throw new Error('refused') })
  await vm.onCheck()
  await vm.onCopy()
  assert.deepEqual(log.map(([k]) => k), ['fallback'])
})

test('account settings always offer it on the desktop, signed in or not', () => {
  const pane = read('../../src/components/admin/AdminPane.vue')
  assert.match(pane, /<SettingsSection v-if="isDesktop" :title="\$t\('connectionCheck\.title'\)">\s*<ConnectionCheck \/>/)
})

test('every language has the same words, and the message for IT keeps its addresses', async () => {
  const root = new URL('../../src/locales/', import.meta.url)
  const load = async (locale) => (await import(new URL(`${locale}/connectionCheck.js`, root))).default
  const locales = readdirSync(root, { withFileTypes: true }).filter((e) => e.isDirectory() && /^[a-z]{2}-[A-Z]{2}$/.test(e.name)).map((e) => e.name)
  assert.equal(locales.length, 20)
  const keys = Object.keys(await load('zh-CN'))
  for (const code of ['ok', 'proxyPassword', 'inspected', 'blocked', 'unreachable', 'serverTrouble']) assert.ok(keys.includes(code), code)
  for (const locale of locales) {
    const words = await load(locale)
    assert.deepEqual(Object.keys(words), keys, locale)
    assert.match(words.itMessage, /\n\{addresses\}\n/, locale)
  }
})
