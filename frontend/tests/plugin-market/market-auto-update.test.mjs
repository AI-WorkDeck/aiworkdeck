// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2034: Update all / automatic updates. Mixed cases: ok, held for new permissions, held for a newer app,
// failure keeps the old version and does not stop the rest; skills follow the same rules (allowedTools).
import test from 'node:test'
import assert from 'node:assert/strict'
import { planMarketUpdates, runMarketUpdates, isMarketAutoUpdateOn, setMarketAutoUpdate } from '../../src/utils/marketAutoUpdate.js'

const installedPlugins = [
  { id: 'ok', version: '1.0.0', permissions: ['network', 'files'] },
  { id: 'perm', version: '1.0.0', permissions: ['files'] },
  { id: 'host', version: '1.0.0', permissions: [] },
  { id: 'boom', version: '2.0.0', permissions: [] },
  { id: 'same', version: '3.0.0', permissions: [] },
  { id: 'revoked', version: '1.0.0', permissions: [] },
]
const pluginCatalog = [
  { id: 'ok', version: '1.1.0', permissions: ['files', 'network'] },          // same set, other order → ready
  { id: 'perm', version: '1.1.0', permissions: ['files', 'clipboard'] },      // new permission → held
  { id: 'host', version: '2.0.0', requiresHostVersion: '0.99.0' },             // needs a newer app → held
  { id: 'boom', version: '2.1.0' },                                            // ready, install fails
  { id: 'same', version: '3.0.0' },                                            // not newer
  { id: 'revoked', version: '9.0.0', revokedReason: 'pulled' },                // never offered
  { id: 'not-installed', version: '1.0.0' },
]
const installedSkills = [
  { id: 'skill-ok', version: '1.0.0', allowedTools: ['read_document'] },
  { id: 'skill-tools', version: '1.0.0', allowedTools: ['read_document'] },
  { id: 'from-plugin', version: '1.0.0', sourcePluginId: 'ok' },
]
const skillMarket = [
  { id: 'skill-ok', version: '1.0.1', allowedTools: ['read_document'] },
  { id: 'skill-tools', version: '1.1.0', allowedTools: ['read_document', 'write_docx'] },
  { id: 'from-plugin', version: '9.0.0' },
]

test('plan: ready vs held, with the reason; not-newer, revoked, uninstalled and plugin-owned skills left out', () => {
  const plan = planMarketUpdates({ pluginCatalog, installedPlugins, skillMarket, installedSkills })
  const view = Object.fromEntries(plan.map(i => [i.id, [i.status, i.reason || '', (i.added || []).join(',')]]))
  assert.deepEqual(view, {
    ok: ['ready', '', ''],
    perm: ['held', 'permissions', 'clipboard'],
    host: ['held', 'appVersion', ''],
    boom: ['ready', '', ''],
    'skill-ok': ['ready', '', ''],
    'skill-tools': ['held', 'permissions', 'write_docx'],
  })
})

test('run: updates the ready ones in turn, a failure keeps going and is reported, held ones never install', async () => {
  const plan = planMarketUpdates({ pluginCatalog, installedPlugins, skillMarket, installedSkills })
  const calls = []
  const result = await runMarketUpdates(plan, {
    updatePlugin: async (market) => { calls.push('plugin:' + market.id); if (market.id === 'boom') throw new Error('signature mismatch') },
    updateSkill: async (market) => { calls.push('skill:' + market.id) },
  })
  assert.deepEqual(calls, ['plugin:ok', 'plugin:boom', 'skill:skill-ok'])
  assert.deepEqual(result.updated.map(i => i.id), ['ok', 'skill-ok'])
  assert.deepEqual(result.failed.map(f => [f.item.id, f.error]), [['boom', 'signature mismatch']])
  assert.deepEqual(result.held.map(i => i.id).sort(), ['host', 'perm', 'skill-tools'])
})

test('run: stops between items when the caller is no longer current', async () => {
  const plan = planMarketUpdates({ pluginCatalog, installedPlugins })
  let n = 0
  const result = await runMarketUpdates(plan, { updatePlugin: async () => { n++ }, updateSkill: async () => {}, isCurrent: () => n === 0 })
  assert.equal(n, 1)
  assert.equal(result.updated.length, 1)
})

test('setting: automatic updates default ON and can be turned off', () => {
  const m = new Map(); const storage = { getStorageSync: k => m.get(k), setStorageSync: (k, v) => m.set(k, v) }
  assert.equal(isMarketAutoUpdateOn(storage), true)
  setMarketAutoUpdate(false, storage); assert.equal(isMarketAutoUpdateOn(storage), false)
  setMarketAutoUpdate(true, storage); assert.equal(isMarketAutoUpdateOn(storage), true)
})

import { applyPluginUpdate } from '../../src/utils/pluginUpdateFlow.js'
import { readFileSync } from 'node:fs'

function fakeApi(installedAfter, { enableFails = false } = {}) {
  const calls = []
  return { calls, api: {
    install: async m => { calls.push(['install', m.id]) },
    getPlugins: async () => [installedAfter],
    setEnabled: async (id, on) => { calls.push(['enable', id, on]); if (enableFails) throw new Error('host too old') },
  } }
}

test('shared update path: an enabled plugin is re-enabled only when version and permission set match', async () => {
  const market = { id: 'p', version: '1.1.0', permissions: ['network', 'files'] }
  let f = fakeApi({ id: 'p', version: '1.1.0', permissions: ['files', 'network'] })
  assert.equal((await applyPluginUpdate(market, { id: 'p', enabled: true }, f.api)).hint, '')
  assert.deepEqual(f.calls, [['install', 'p'], ['enable', 'p', true]])
  f = fakeApi({ id: 'p', version: '1.1.0', permissions: ['files', 'network', 'clipboard'] })
  assert.equal((await applyPluginUpdate(market, { id: 'p', enabled: true }, f.api)).hint.key, 'market.updateConfirmationChangedHint')
  assert.deepEqual(f.calls, [['install', 'p']], 'installed permissions differ from what was approved: stays off')
  f = fakeApi({ id: 'p', version: '1.1.0', permissions: ['files', 'network'] })
  await applyPluginUpdate(market, { id: 'p', enabled: false }, f.api)
  assert.deepEqual(f.calls, [['install', 'p']], 'a disabled plugin stays disabled')
  f = fakeApi({ id: 'p', version: '1.1.0', permissions: ['files', 'network'] }, { enableFails: true })
  assert.equal((await applyPluginUpdate(market, { id: 'p', enabled: true }, f.api)).hint.key, 'market.updatedDisabledHint')
})

test('wiring: Installed header has Update all (N), held rows say 有更新 with the reason, Settings toggle, auto-run hook', () => {
  const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
  const panel = read('components/MarketSidebarPanel.vue')
  assert.match(panel, /v-if="readyUpdateCount"[^>]*data-update-all[\s\S]{0,200}\$t\('market\.updateAllBtn', \{ n: readyUpdateCount \}\)/)
  assert.match(panel, /async updateAll\(\)[\s\S]{0,200}await updateAllMarketItems\(\)/)
  assert.match(panel, /stateLabel: updatable \|\| held \? this\.\$t\('market\.updateAvailable'\)/)
  assert.match(panel, /stateTitle: held \? this\.heldReasonText\(held\)/)
  const settings = read('components/userprofile/PersonalSettingsPanel.vue')
  assert.match(settings, /\$t\('market\.autoUpdateLabel'\)[\s\S]{0,200}@change="onMarketAutoUpdateChange"/)
  const pane = read('components/MarketPane.vue')
  assert.match(pane, /await applyPluginUpdate\(/, 'the one-by-one Update button uses the same path')
  const overview = read('pages/project-overview/project-overview.vue')
  assert.match(overview, /this\._stopMarketAutoUpdates = startMarketAutoUpdates\(\)\s*\n\s*this\._stopPluginUpdateChecks = startPluginUpdateChecks\(\)/, 'listen before the first check')
  const auto = read('composables/useMarketAutoUpdate.js')
  assert.match(auto, /if \(!isMarketAutoUpdateOn\(\) \|\| running\) return/)
  assert.match(auto, /updatePlugin: async \(market, local\) => \{\s*const \{ hint \} = await applyPluginUpdate\(market, local, pluginApi\)/)
  for (const locale of ['zh-CN', 'en-US', 'ja-JP', 'ar-SA']) {
    const text = read(`locales/${locale}/market.js`)
    for (const key of ['updateAllBtn', 'heldNewPermissions', 'heldNeedsNewerApp', 'autoUpdateLabel']) assert.match(text, new RegExp(key), locale + ' ' + key)
  }
})
