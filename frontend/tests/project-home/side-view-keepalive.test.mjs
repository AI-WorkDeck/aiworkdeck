// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2055 S1b: plugin side views stay alive (last 4) instead of being rebuilt on every panel switch or collapse,
// and every plugin view shows a host skeleton from the first frame until the plugin's first bridge call.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { touchSidePool, SIDE_POOL_MAX } from '../../src/pages/project-overview/shellContext.js'

const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
const pane = readFileSync(new URL('../../src/components/PluginPane.vue', import.meta.url), 'utf8')

test('the side pool keeps the most recent plugin side views, newest first, capped', () => {
  let lru = []
  for (const key of ['plugin-a', 'plugin-b', 'plugin-a', 'plugin-c', 'plugin-d', 'plugin-e']) lru = touchSidePool(lru, key)
  assert.equal(SIDE_POOL_MAX, 4)
  assert.deepEqual(lru, ['plugin-e', 'plugin-d', 'plugin-c', 'plugin-a'])
  assert.equal(touchSidePool(lru, 'plugin-e'), lru, 'touching the newest returns the same array (no re-render)')
  assert.deepEqual(touchSidePool(lru, null), lru)
})

test('plugin side views render outside the collapse v-if, one kept-alive PluginPane per pooled plugin', () => {
  const collapseIf = page.indexOf('<view v-if="!sidebarCollapsed" class="sidebar-content" v-show="!sidePluginShown">')
  assert.ok(collapseIf > 0, 'core sidebar content is hidden (v-show), not unmounted, while a plugin side view shows')
  const pool = page.indexOf('v-for="p in sidePluginPool"')
  assert.ok(pool > collapseIf, 'pool is a sibling after the core content')
  const poolBlock = page.slice(pool, page.indexOf('</view>', page.indexOf('<PluginPane', pool)))
  assert.match(poolBlock, /v-show="!sidebarCollapsed && activeDynamicPlugin && activeDynamicPlugin.key === p.key"/)
  assert.match(poolBlock, /surface="sidebar"/)
  assert.doesNotMatch(page, /v-else-if="activeDynamicPlugin && activeDynamicPlugin.sidebarView"\s*\n\s*:key=/, 'the old rebuilt-per-switch side PluginPane is gone')
})

test('PluginPane shows a skeleton until the plugin makes its first bridge call (or 1.5 s)', () => {
  assert.match(pane, /class="plugin-skeleton"/)
  assert.match(pane, /v-if="isWebPlugin && !pluginAlive && !authorizationInvalid[^"]*" class="plugin-skeleton"/)
  const onMessage = pane.slice(pane.indexOf('async onMessage(event)'), pane.indexOf('reply(seq, out, generation)'))
  assert.match(onMessage, /this\.pluginAlive = true/)
  assert.ok(onMessage.indexOf('this.pluginAlive = true') < onMessage.indexOf('verifyAuthorization'), 'marked alive before the authorization round trip')
  assert.match(pane, /SKELETON_MAX_MS = 1500/)
})

test('keep-alive never outlives revocation: a disabled plugin leaves the pool and every bridge call re-verifies', () => {
  const computed = page.slice(page.indexOf('sidePluginPool() {'), page.indexOf('sidePluginShown() {'))
  assert.match(computed, /this\.documentAvailablePlugins\.find\(/, 'the pool is drawn from the live plugin list, so disabling unmounts the kept iframe')
  const onMessage = pane.slice(pane.indexOf('async onMessage(event)'), pane.indexOf('reply(seq, out, generation)'))
  assert.match(onMessage, /verifyAuthorization/, 'a kept-alive pane still re-reads the plugin list on each call')
})
