// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// patrol 20261202-1130: plugin Uninstall ran on one click. Both entry points (list card and
// detail pane) must ask first, and Cancel must not call the uninstall API.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const read = rel => readFileSync(new URL(rel, import.meta.url), 'utf8')
const pane = read('../../src/components/MarketPane.vue')
const detail = read('../../src/components/MarketDetailPane.vue')

function method(source, name, deps) {
  const match = new RegExp(`\\n    (?:async )?${name}\\([^\\n]*\\) \\{`).exec(source)
  assert.ok(match, `SFC method ${name} exists`)
  const end = source.indexOf('\n    },', match.index)
  return new Function(...Object.keys(deps), `return ({${source.slice(match.index, end + 6)}}).${name}`)(...Object.values(deps))
}

function deps(confirm) {
  const calls = { modal: [], uninstall: [] }
  const uni = {
    showModal: opts => { calls.modal.push(opts); opts.success({ confirm }) },
    showToast() {},
  }
  const uninstallMarketPlugin = async id => { calls.uninstall.push(id) }
  return { calls, d: { uni, uninstallMarketPlugin, errorText: (_e, f) => f, console: { error() {} } } }
}

const $t = (key, params) => (params ? `${key}:${JSON.stringify(params)}` : key)

for (const confirm of [false, true]) {
  test(`market list card: Uninstall asks first (${confirm ? 'confirm uninstalls' : 'cancel keeps the plugin'})`, async () => {
    const { calls, d } = deps(confirm)
    const fn = method(pane, 'uninstallPlugin', d)
    const vm = { pluginBusyId: '', $t, loadPlugins: async () => {}, loadPluginMarket: async () => {}, notifyMarketChanged() {} }
    await fn.call(vm, { id: 'pitch-materials', name: 'Bids and Proposals' })
    assert.equal(calls.modal.length, 1)
    assert.equal(calls.modal[0].title, 'market.confirmUninstallPluginTitle')
    assert.match(calls.modal[0].content, /Bids and Proposals/)
    assert.deepEqual(calls.uninstall, confirm ? ['pitch-materials'] : [])
    assert.equal(vm.pluginBusyId, '')
  })

  test(`market detail pane: Uninstall asks first (${confirm ? 'confirm uninstalls' : 'cancel keeps the plugin'})`, async () => {
    const { calls, d } = deps(confirm)
    const fn = method(detail, 'doUninstallPlugin', d)
    const vm = { busy: false, $t, spec: { id: 'pitch-materials' }, display: { name: 'Bids and Proposals' }, reload: async () => {}, notifyChanged() {} }
    await fn.call(vm)
    assert.equal(calls.modal.length, 1)
    assert.match(calls.modal[0].content, /Bids and Proposals/)
    assert.deepEqual(calls.uninstall, confirm ? ['pitch-materials'] : [])
    assert.equal(vm.busy, false)
  })
}

test('every locale has the uninstall confirm strings with the {name} slot', () => {
  const dir = new URL('../../src/locales/', import.meta.url)
  const locales = readdirSync(dir, { withFileTypes: true }).filter(e => e.isDirectory()).map(e => e.name)
  assert.ok(locales.length >= 20)
  for (const loc of locales) {
    const src = readFileSync(new URL(`${loc}/market.js`, dir), 'utf8')
    assert.match(src, /confirmUninstallPluginTitle["']?:/, `${loc} title`)
    assert.match(src, /confirmUninstallPluginContent["']?:\s*["'][^\n]*\{name\}/, `${loc} content`)
  }
})
