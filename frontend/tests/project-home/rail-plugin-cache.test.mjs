// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2055 S2a: the rail draws the last known plugins while the backend starts. Lead condition: cached items are
// inert until the live plugin list confirms them — a disabled or revoked plugin can never be opened from the cache.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { saveRailPluginCache, loadRailPluginCache, hasRailPluginCache, RAIL_PLUGIN_CACHE_KEY } from '../../src/pages/project-overview/railPluginCache.js'

const store = (init = {}) => { const s = { ...init }; return { s, getStorageSync: (k) => (k in s ? s[k] : ''), setStorageSync: (k, v) => { s[k] = v } } }
const live = {
  key: 'plugin-calendar', pluginId: 'calendar', labelKey: 'calendar.railSchedule', label: 'Schedule', hasDeclaredViews: true,
  views: [{ id: 'side', placement: 'sidebar', scope: 'global', url: 'http://127.0.0.1:5269/plugins/calendar/side.html' }],
  frontendEntry: 'http://127.0.0.1:5269/plugins/calendar/index.html', permissions: ['calendar.read'], tools: [{ name: 't' }],
}

test('only what the rail draws is cached: no entry URLs, permissions or tools', () => {
  const st = store()
  saveRailPluginCache(st, [live])
  const saved = JSON.stringify(st.s[RAIL_PLUGIN_CACHE_KEY])
  for (const leak of ['http://', 'permissions', 'calendar.read', 'tools', 'frontendEntry']) assert.ok(!saved.includes(leak), leak)
  assert.equal(hasRailPluginCache(st), true)
})

test('loaded items are pending, keep their views for rail placement, and get host icons', () => {
  const st = store(); saveRailPluginCache(st, [live])
  const [item] = loadRailPluginCache(st, (p) => ({ ...p, avatarUrl: 'icon:' + p.pluginId }))
  assert.equal(item.pending, true)
  assert.equal(item.key, 'plugin-calendar')
  assert.deepEqual(item.sidebarView, { id: 'side', placement: 'sidebar', scope: 'global' })
  assert.equal(item.workspaceView, null)
  assert.equal(item.avatarUrl, 'icon:calendar')
})

test('no cache or a damaged one: nothing cached, classic launch', () => {
  for (const bad of ['', null, { v: 2, items: [] }, { v: 1, items: 'x' }]) {
    const st = store({ [RAIL_PLUGIN_CACHE_KEY]: bad })
    assert.equal(hasRailPluginCache(st), false)
    assert.deepEqual(loadRailPluginCache(st), [])
  }
  const st = store({ [RAIL_PLUGIN_CACHE_KEY]: { v: 1, items: [{ key: 'files', pluginId: 'x' }, { key: 'plugin-a' }, null] } })
  assert.deepEqual(loadRailPluginCache(st), [], 'core keys and malformed items are never cached rail plugins')
  assert.equal(hasRailPluginCache({ getStorageSync() { throw new Error('x') } }), false)
})

// --- workbench wiring -------------------------------------------------------------------------------------------
const src = (rel) => readFileSync(new URL('../../src/pages/project-overview/' + rel, import.meta.url), 'utf8')
const railSort = src('railSort.js')
const page = src('project-overview.vue')
const body = railSort.slice(railSort.indexOf('onRailBtnTap(key) {') + 'onRailBtnTap(key) {'.length, railSort.indexOf('\n  },', railSort.indexOf('onRailBtnTap(key) {')))
const onRailBtnTap = new Function('HOST_REVIEWS_KEY', `return function (key) {${body}}`)('host-reviews')
const replayBody = page.slice(page.indexOf('replayPendingRailTap() {') + 'replayPendingRailTap() {'.length, page.indexOf('    },', page.indexOf('replayPendingRailTap() {')))
const replayPendingRailTap = new Function(replayBody)

function workbench() {
  const opened = []
  return { opened, railEditMode: false, dynamicPluginsLoaded: false, dynamicPlugins: [], pendingRailKey: null,
    cachedRailPlugins: [{ key: 'plugin-calendar', pending: true }, { key: 'plugin-gone', pending: true }],
    toggleLeftPane(k) { opened.push(k) }, openReviewsEntry() {}, onRailBtnTap, replayPendingRailTap }
}

test('a click on a cached item opens nothing; it is replayed once the live list confirms the plugin', () => {
  const w = workbench()
  w.onRailBtnTap('plugin-calendar')
  assert.deepEqual(w.opened, [])
  assert.equal(w.pendingRailKey, 'plugin-calendar')
  w.dynamicPluginsLoaded = true; w.dynamicPlugins = [{ key: 'plugin-calendar' }]
  w.replayPendingRailTap()
  assert.deepEqual(w.opened, ['plugin-calendar'])
})

test('a cached plugin that was disabled or revoked meanwhile is never opened', () => {
  const w = workbench()
  w.onRailBtnTap('plugin-gone')
  w.dynamicPluginsLoaded = true; w.dynamicPlugins = [{ key: 'plugin-calendar' }]
  w.replayPendingRailTap()
  assert.deepEqual(w.opened, [])
  assert.equal(w.pendingRailKey, null)
})

test('core rail items stay usable while plugins are pending', () => {
  const w = workbench()
  w.onRailBtnTap('files')
  assert.deepEqual(w.opened, ['files'])
})

test('cached items feed only the rail; the live list replaces them, a failed load clears them', () => {
  assert.match(page, /railDynamicPlugins\(\) \{\n\s*return this\.dynamicPluginsLoaded \? this\.dynamicPlugins : this\.cachedRailPlugins/)
  const left = page.slice(page.indexOf('LEFT_SIDEBAR_PLUGINS() {'), page.indexOf('LEFT_SIDEBAR_PLUGINS() {') + 2500)
  assert.match(left, /this\.railDynamicPlugins\.filter/)
  assert.equal((page.match(/cachedRailPlugins/g) || []).length, 5, 'no other consumer (side pool, tabs, bridge) may read the cache')
  const load = page.slice(page.indexOf('async loadDynamicPlugins() {'), page.indexOf('getTabDisplayName(file) {'))
  assert.match(load, /this\.dynamicPluginsLoaded = true\n\s*this\.cachedRailPlugins = \[\]\n\s*saveRailPluginCache\(uniStorage, this\.dynamicPlugins\)/)
  assert.match(load, /catch \(e\) \{[\s\S]*this\.cachedRailPlugins = \[\][\s\S]*this\.pendingRailKey = null/)
  assert.match(page, /'is-pending': p\.pending/)
})
